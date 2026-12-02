package ai.bale.chess.session;

import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.transport.ReliableChannel;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Call orchestration independent of Android. A CallPort must bind connected
 * channels to an authenticated peer and report every terminal call event.
 * CallPort itself does not identify individual call generations, so callers
 * must not reuse it until old callbacks are drained. Listener callbacks run on
 * this controller's worker, except MatchSession callbacks on its own worker. */
public final class InvitationController implements AutoCloseable {
    public enum State { IDLE, INVITING, RINGING_INCOMING, CONNECTING, IN_GAME, ENDED }
    public interface Listener {
        default void onState(State state,String reason) {}
        default void onIncoming(String peerId,String displayName) {}
        default void onMatch(MatchSession match) {}
        default void onError(String code) {}
    }
    private final AuthPort auth;
    private final ContactsService contacts;
    private final CallPort calls;
    private final ResumeStore resumeStore;
    private final Listener listener;
    private final MatchSession.Listener matchListener;
    private final long ringMillis, callSpacingMillis;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"bale-chess-call");t.setDaemon(true);return t;
    });
    private final java.util.concurrent.ExecutorService dialer=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"bale-chess-dial");t.setDaemon(true);return t;});
    private long generation;
    private volatile State state=State.IDLE;
    private volatile MatchSession match;
    private String peer, resumeGameId;
    private MatchSession.Role role;
    private CompletableFuture<CallPort.AdmissionDecision> pendingAdmission;
    private ScheduledFuture<?> timeout;
    private long lastAttempt=Long.MIN_VALUE;
    private boolean closed, dialPending;

    public InvitationController(AuthPort auth,ContactsService contacts,CallPort calls,ResumeStore store,
                                Listener listener,MatchSession.Listener matchListener) {
        this(auth,contacts,calls,store,listener,matchListener,Duration.ofSeconds(45),Duration.ofSeconds(5));
    }
    public InvitationController(AuthPort auth,ContactsService contacts,CallPort calls,ResumeStore store,
                                Listener listener,MatchSession.Listener matchListener,Duration ringTimeout,Duration callSpacing) {
        this.auth=Objects.requireNonNull(auth);this.contacts=Objects.requireNonNull(contacts);this.calls=Objects.requireNonNull(calls);
        this.resumeStore=store;this.listener=listener==null?new Listener(){}:listener;
        this.matchListener=matchListener==null?new MatchSession.Listener(){}:matchListener;
        this.ringMillis=ringTimeout.toMillis();this.callSpacingMillis=callSpacing.toMillis();
        if(ringMillis<=0 || callSpacingMillis<0)throw new IllegalArgumentException("invalid call timing");
        calls.setAdmissionHandler((id,name)->{
            CompletableFuture<CallPort.AdmissionDecision> result=new CompletableFuture<>();
            if(!execute(()->incoming(id,name,result))) result.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            return result;
        });
        calls.setCallListener(new CallPort.CallListener() {
            @Override public void onConnected(String id,ReliableChannel channel){if(!execute(()->connected(id,channel))) channel.close();}
            @Override public void onDisconnected(String id,String reason){execute(()->terminal(id,reason));}
            @Override public void onFailed(String id,CallPort.PlaceCallResult reason){execute(()->terminal(id,reason.name()));}
        });
    }
    public State state(){return state;}
    public MatchSession match(){return match;}
    /** Validate against the live core candidate list, not the supplied object alone. */
    public CompletableFuture<Void> invite(InviteCandidate candidate,String resumeGameId) {
        return submit(()->{
            if((state!=State.IDLE && state!=State.ENDED) || dialPending)throw new IllegalStateException("call already active or cancellation pending");
            if(!auth.isAuthenticated() || auth.currentUser()==null)throw new IllegalStateException("not authenticated");
            Objects.requireNonNull(candidate);
            InviteCandidate eligible=contacts.list("").stream().filter(c->c.peerId().equals(candidate.peerId())).findFirst().orElseThrow(()->new IllegalArgumentException("not an eligible contact"));
            long now=System.nanoTime();
            if(lastAttempt!=Long.MIN_VALUE && now-lastAttempt<TimeUnit.MILLISECONDS.toNanos(callSpacingMillis))throw new IllegalStateException("call rate limited");
            lastAttempt=now;peer=eligible.peerId();role=MatchSession.Role.JOINER;this.resumeGameId=resumeGameId;
            transition(State.INVITING,null);armTimeout();
            final long attempt=++generation;final String target=peer;dialPending=true;
            dialer.execute(()->{
                CallPort.PlaceCallResult response;
                try {response=calls.placeCall(target);} catch(Exception ex){response=CallPort.PlaceCallResult.TRANSPORT;}
                final CallPort.PlaceCallResult result=response;
                boolean queued=execute(()->{
                    dialPending=false;
                    if(attempt!=generation) {
                        // A timed-out/cancelled dial may finish after discard. Re-discard
                        // a late success before allowing a subsequent attempt.
                        if(result==CallPort.PlaceCallResult.OK) calls.discardCall(target);
                        return;
                    }
                    if(state!=State.INVITING) return;
                    if(result==null || result!=CallPort.PlaceCallResult.OK){finish(result==null?"TRANSPORT":result.name(),true);return;}
                    transition(State.CONNECTING,null);
                });
                // Close can shut down the control worker while a dial is blocked.
                if(!queued && result==CallPort.PlaceCallResult.OK) calls.discardCall(target);
            });
        });
    }
    private void incoming(String id,String name,CompletableFuture<CallPort.AdmissionDecision> decision) {
        if(closed || !auth.isAuthenticated() || auth.currentUser()==null || (state!=State.IDLE && state!=State.ENDED)) {
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);return;
        }
        Contact known=contacts.allContacts("").stream().filter(c->c.peerId().equals(id)).findFirst().orElse(null);
        if(known==null || known.kind()!=EntityKind.USER) {decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);return;}
        if(!known.isInvitable()) {decision.complete(CallPort.AdmissionDecision.REJECT);return;}
        peer=id;role=MatchSession.Role.HOST;pendingAdmission=decision;
        transition(State.RINGING_INCOMING,null);armTimeout();listener.onIncoming(id,known.displayName());
    }
    public CompletableFuture<Void> respondIncoming(boolean accept) {return submit(()->{
        if(state!=State.RINGING_INCOMING || pendingAdmission==null)throw new IllegalStateException("no incoming call");
        CompletableFuture<CallPort.AdmissionDecision> d=pendingAdmission;pendingAdmission=null;
        if(accept){transition(State.CONNECTING,null);d.complete(CallPort.AdmissionDecision.ACCEPT);}
        else {d.complete(CallPort.AdmissionDecision.REJECT);finish("DECLINED",false);}
    });}
    public CompletableFuture<Void> cancel(){return submit(()->{
        if(state==State.IDLE || state==State.ENDED)return;
        if(pendingAdmission!=null){pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);pendingAdmission=null;}
        finish("CANCELLED",true);
    });}
    private void connected(String id,ReliableChannel channel) {
        if(closed || (state!=State.CONNECTING && state!=State.INVITING) || !Objects.equals(peer,id) || channel==null || !channel.isOpen()) {
            if(channel!=null)channel.close();return;
        }
        if(state==State.INVITING)transition(State.CONNECTING,null);
        AuthUser user=auth.currentUser();
        if(!auth.isAuthenticated() || user==null){channel.close();finish("NOT_AUTHENTICATED",true);return;}
        MatchSession.Listener wrapped=new MatchSession.Listener() {
            @Override public void onState(MatchSession.State s) {
                matchListener.onState(s);
                execute(()->{if(s==MatchSession.State.IN_GAME && state==State.CONNECTING) {if(timeout!=null){timeout.cancel(false);timeout=null;}transition(State.IN_GAME,null);}
                    else if(s==MatchSession.State.ENDED && state!=State.ENDED) finish("CHANNEL_ENDED",true);});
            }
            @Override public void onSnapshot(ai.bale.chess.model.GameSnapshot s){matchListener.onSnapshot(s);}
            @Override public void onReject(String c,String m){matchListener.onReject(c,m);}
            @Override public void onDrawOffer(){matchListener.onDrawOffer();}
            @Override public void onDrawResponse(boolean a,String r){matchListener.onDrawResponse(a,r);}
            @Override public void onRematchOffer(){matchListener.onRematchOffer();}
            @Override public void onRematchResponse(boolean a){matchListener.onRematchResponse(a);}
            @Override public void onChat(ai.bale.chess.chat.ChatMessage m){matchListener.onChat(m);}
            @Override public void onError(String c,String m){matchListener.onError(c,m);}
        };
        match=new MatchSession(role,user.peerId(),user.displayName(),peer,channel,wrapped,resumeStore,resumeGameId);
        listener.onMatch(match);
        match.start().whenComplete((unused,err)->{if(err!=null)execute(()->finish("TRANSPORT",true));});
    }
    private void terminal(String id,String reason){if(Objects.equals(id,peer) && state!=State.ENDED && state!=State.IDLE)finish(reason,false);}
    private void armTimeout(){
        if(timeout!=null)timeout.cancel(false);
        timeout=worker.schedule(()->{
            if(pendingAdmission!=null){pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);pendingAdmission=null;}
            finish("TIMEOUT",true);
        },ringMillis,TimeUnit.MILLISECONDS);
    }
    private void finish(String reason,boolean discard) {
        if(state==State.ENDED)return;
        generation++;
        if(pendingAdmission!=null){pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);pendingAdmission=null;}
        if(timeout!=null){timeout.cancel(false);timeout=null;}
        if(match!=null){match.close();match=null;}
        String oldPeer=peer;transition(State.ENDED,reason);
        if(discard && oldPeer!=null)calls.discardCall(oldPeer);
    }
    private void transition(State next,String reason){state=next;listener.onState(next,reason);}
    private boolean execute(Runnable r){try{worker.execute(r);return true;}catch(RejectedExecutionException ex){return false;}}
    private CompletableFuture<Void> submit(Action a){
        CompletableFuture<Void> f=new CompletableFuture<>();
        if(!execute(()->{try{if(closed)throw new IllegalStateException("closed");a.run();f.complete(null);}catch(Exception e){f.completeExceptionally(e);}}))f.completeExceptionally(new IllegalStateException("closed"));
        return f;
    }
    @Override public void close(){execute(()->{
        if(closed)return;closed=true;
        if(pendingAdmission!=null){pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);pendingAdmission=null;}
        finish("CLOSED",true);dialer.shutdownNow();worker.shutdown();
    });}
    private interface Action{void run() throws Exception;}
}
