package ai.bale.chess.android;

import ai.bale.chess.session.CallPort;
import ai.bale.chess.transport.FramedChannel;
import ai.bale.proxy.LkManagerNative;
import ai.bale.proxy.LkTunnel;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Prototype JNI call adapter. SessionEvent.Connected is forwarded only after
 * an app-only QUIC channel has opened. No TUN, NAT or SOCKS is started.
 * Call from a worker, never the UI thread. This adapter has not yet been
 * exercised against real accounts or Android lifecycle tests. */
public final class NativeCallPort implements CallPort,AutoCloseable {
    private final long signaling,client,server;
    private final ExecutorService io=Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"chess-native-call");t.setDaemon(true);return t;});
    private final Map<String,Session> sessions=new ConcurrentHashMap<>();
    private volatile CallListener listener=new CallListener() {};
    private volatile AdmissionHandler admission=(peer,name)->CompletableFuture.completedFuture(AdmissionDecision.SILENTLY_IGNORE);
    private volatile boolean closed;
    private volatile String outgoingPeer;

    public NativeCallPort(long signalingHandle) {
        if(signalingHandle==0)throw new IllegalArgumentException("signaling handle required");
        signaling=signalingHandle;
        client=LkManagerNative.nativeClientManager(signaling);
        server=LkManagerNative.nativeServerManager(signaling);
        if(client==0 || server==0) {
            if(client!=0)LkManagerNative.nativeClientDestroy(client);
            if(server!=0)LkManagerNative.nativeServerDestroy(server);
            throw new IllegalStateException("native call manager initialization failed");
        }
        // These callbacks arrive on native threads: an exception escaping into
        // JNI aborts the process, so every body is contained.
        LkManagerNative.SessionListener nativeListener=new LkManagerNative.SessionListener() {
            public void onConnected(String peerId,long tunnelHandle){
                try {begin(peerId,tunnelHandle);} catch(Throwable t){CrashLog.record(t,"call-connected");}
            }
            public void onDisconnected(String peerId){
                try {terminal(peerId,"disconnected");} catch(Throwable t){CrashLog.record(t,"call-disconnected");}
            }
            public void onFailed(String peerId){
                try {terminal(peerId,"failed");} catch(Throwable t){CrashLog.record(t,"call-failed");}
            }
        };
        if(!LkManagerNative.nativeClientSubscribe(client,nativeListener) || !LkManagerNative.nativeServerSubscribe(server,nativeListener)) {
            close();throw new IllegalStateException("native event subscription failed");
        }
        LkManagerNative.nativeSetAdmission(server,(peer,name)->{
            try {
                AdmissionDecision result=admission.decide(peer,name).get(45,TimeUnit.SECONDS);
                if(result==AdmissionDecision.ACCEPT)return 0;
                if(result==AdmissionDecision.REJECT)return 1;
                return 2;
            } catch(Exception e){return 1;}
        });
    }
    @Override public PlaceCallResult placeCall(String peerId) throws Exception {
        if(closed) return PlaceCallResult.TRANSPORT;
        outgoingPeer=peerId;
        CompletableFuture<Integer> result=new CompletableFuture<>();
        try {
            LkManagerNative.nativePlaceCall(client,peerId,NativeAwait.continuation(result));
        } catch (RuntimeException | LinkageError failure) {
            return PlaceCallResult.TRANSPORT;
        }
        int code;
        try {code=result.get(60,TimeUnit.SECONDS);}
        catch(Exception failure) {discardCall(peerId);throw failure;}
        if(code!=0 && peerId.equals(outgoingPeer))outgoingPeer=null;
        switch(code){case 0:return PlaceCallResult.OK;case 1:return PlaceCallResult.REJECTED;
            case 2:return PlaceCallResult.NO_PEER;case 3:return PlaceCallResult.NOT_AUTHENTICATED;
            default:return PlaceCallResult.TRANSPORT;}
    }
    @Override public void discardCall(String peerId) {
        Session s=sessions.get(peerId);if(s!=null)s.finish("cancelled");
        if(peerId.equals(outgoingPeer))outgoingPeer=null;
        if(!closed)nativeDiscard(signaling,client,peerId);
    }
    @Override public void setCallListener(CallListener listener){this.listener=listener==null?new CallListener(){}:listener;}
    @Override public void setAdmissionHandler(AdmissionHandler handler){if(handler==null)throw new IllegalArgumentException("admission required");admission=handler;}
    private void begin(String peer,long handle){
        if(closed){new LkTunnel(handle).close();return;}
        Session next=new Session(peer,handle);Session previous=sessions.putIfAbsent(peer,next);
        if(previous!=null){next.tunnel.close();return;}
        try {io.execute(()->{
            try {next.ready(NativeAppStream.open(handle,30_000));}
            catch(Exception | LinkageError ex){next.finish("application channel failed");if(!closed)nativeDiscard(signaling,client,peer);}
        });} catch(java.util.concurrent.RejectedExecutionException ex){next.finish("closed");}
    }
    private void terminal(String peer,String reason) {
        Session session=sessions.remove(peer);
        if(session!=null)session.finish(reason);
        else if(!closed && peer.equals(outgoingPeer))listener.onFailed(peer,PlaceCallResult.TRANSPORT);
        if(peer.equals(outgoingPeer))outgoingPeer=null;
    }
    private final class Session {
        final String peer;final LkTunnel tunnel;boolean ended,announced;NativeAppStream stream;FramedChannel channel;
        Session(String peer,long handle){this.peer=peer;tunnel=new LkTunnel(handle);}
        synchronized void ready(NativeAppStream opened) {
            if(ended || closed){opened.close();return;}
            stream=opened;
            // Framing is applied by the core channel; start it now so frames
            // that arrive before the session installs its listener are buffered.
            FramedChannel framed=new FramedChannel(opened);
            framed.start();
            channel=framed;announced=true;listener.onConnected(peer,framed);
        }
        synchronized void finish(String reason) {
            if(ended)return;ended=true;
            sessions.remove(peer,this);
            if(channel!=null)channel.close();
            if(stream!=null)stream.close();
            tunnel.close();
            if(!closed){if(announced)listener.onDisconnected(peer,reason);else listener.onFailed(peer,PlaceCallResult.TRANSPORT);}
        }
    }
    @Override public void close() {
        if(closed)return;
        String pending=outgoingPeer;
        if(pending!=null)nativeDiscard(signaling,client,pending);
        for(String peer:sessions.keySet())if(!peer.equals(pending))nativeDiscard(signaling,client,peer);
        closed=true;
        for(Session s:sessions.values())s.finish("closed");sessions.clear();
        LkManagerNative.nativeClientDestroy(client);LkManagerNative.nativeServerDestroy(server);io.shutdownNow();
    }
    private static native void nativeDiscard(long signaling,long clientManager,String peerId);
}
