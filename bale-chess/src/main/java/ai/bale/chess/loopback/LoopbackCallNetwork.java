package ai.bale.chess.loopback;

import ai.bale.chess.session.CallPort;
import ai.bale.chess.transport.FramedChannel;
import ai.bale.chess.transport.LoopbackByteStream;
import ai.bale.chess.transport.ReliableChannel;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process two-endpoint call network for JVM tests and the loopback demo.
 *
 * <p><strong>This is not a Bale connection.</strong> It carries the same
 * application byte stream and framing as the real JNI adapter, so the session,
 * protocol and chess layers are exercised end to end, but no Bale account,
 * signaling server, LiveKit SFU or network transport is involved. Nothing here
 * may be reported as evidence of real Bale connectivity.</p>
 */
public final class LoopbackCallNetwork implements AutoCloseable {
    private final Map<String, Endpoint> endpoints = new ConcurrentHashMap<>();
    private final Map<String, ActiveCall> calls = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "bale-chess-loopback");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Registers an endpoint. Peer ids must be unique per network. */
    public CallPort endpoint(String peerId) {
        if (closed.get()) throw new IllegalStateException("network closed");
        if (peerId == null || peerId.trim().isEmpty()) throw new IllegalArgumentException("peer id required");
        Endpoint endpoint = new Endpoint(peerId);
        Endpoint previous = endpoints.putIfAbsent(peerId, endpoint);
        if (previous != null) throw new IllegalArgumentException("duplicate peer id: " + peerId);
        return endpoint;
    }

    private String callKey(String a, String b) {
        return a.compareTo(b) < 0 ? a + "\u0000" + b : b + "\u0000" + a;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (ActiveCall call : calls.values()) call.close();
        calls.clear();
        executor.shutdownNow();
    }

    private final class Endpoint implements CallPort {
        private final String peerId;
        private volatile CallListener listener = new CallListener() {};
        private volatile AdmissionHandler admission =
                (peer, name) -> CompletableFuture.completedFuture(AdmissionDecision.SILENTLY_IGNORE);

        Endpoint(String peerId) {
            this.peerId = peerId;
        }

        @Override public PlaceCallResult placeCall(String target) {
            if (closed.get()) return PlaceCallResult.TRANSPORT;
            if (target == null || target.equals(peerId)) return PlaceCallResult.NO_PEER;
            Endpoint other = endpoints.get(target);
            if (other == null) return PlaceCallResult.NO_PEER;
            String key = callKey(peerId, target);
            ActiveCall call = new ActiveCall(key, this, other);
            if (calls.putIfAbsent(key, call) != null) return PlaceCallResult.REJECTED;
            try {
                AdmissionDecision decision = other.admission
                        .decide(peerId, other.peerId)
                        .get(30, TimeUnit.SECONDS);
                if (decision == AdmissionDecision.SILENTLY_IGNORE) {
                    calls.remove(key, call);
                    return PlaceCallResult.NO_PEER;
                }
                if (decision != AdmissionDecision.ACCEPT) {
                    calls.remove(key, call);
                    return PlaceCallResult.REJECTED;
                }
                LoopbackByteStream[] streams = LoopbackByteStream.pair(97);
                FramedChannel callerSide = new FramedChannel(streams[0]);
                FramedChannel calleeSide = new FramedChannel(streams[1]);
                call.attach(callerSide, calleeSide);
                if (!call.isOpen()) {
                    callerSide.close();
                    calleeSide.close();
                    calls.remove(key, call);
                    return PlaceCallResult.REJECTED;
                }
                callerSide.start();
                calleeSide.start();
                executor.execute(() -> {
                    if (call.isOpen()) listener.onConnected(target, callerSide);
                });
                executor.execute(() -> {
                    if (call.isOpen()) other.listener.onConnected(peerId, calleeSide);
                });
                return PlaceCallResult.OK;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                calls.remove(key, call);
                return PlaceCallResult.TRANSPORT;
            } catch (Exception ex) {
                calls.remove(key, call);
                return PlaceCallResult.TRANSPORT;
            }
        }

        @Override public void discardCall(String target) {
            if (target == null) return;
            ActiveCall call = calls.remove(callKey(peerId, target));
            if (call != null) call.close();
        }

        @Override public void setCallListener(CallListener listener) {
            this.listener = listener == null ? new CallListener() {} : listener;
        }

        @Override public void setAdmissionHandler(AdmissionHandler handler) {
            this.admission = Objects.requireNonNull(handler, "admission");
        }

        String peerId() {
            return peerId;
        }

        CallListener callListener() {
            return listener;
        }
    }

    private final class ActiveCall {
        private final String key;
        private final Endpoint caller;
        private final Endpoint callee;
        private final AtomicBoolean open = new AtomicBoolean(true);
        private volatile FramedChannel callerSide;
        private volatile FramedChannel calleeSide;
        private final Set<String> notified = ConcurrentHashMap.newKeySet();

        ActiveCall(String key, Endpoint caller, Endpoint callee) {
            this.key = key;
            this.caller = caller;
            this.callee = callee;
        }

        void attach(FramedChannel a, FramedChannel b) {
            callerSide = a;
            calleeSide = b;
        }

        boolean isOpen() {
            return open.get() && !closed.get();
        }

        void close() {
            if (!open.compareAndSet(true, false)) return;
            FramedChannel a = callerSide;
            FramedChannel b = calleeSide;
            if (a != null) a.close();
            if (b != null) b.close();
            notifyDisconnected(caller, callee.peerId);
            notifyDisconnected(callee, caller.peerId);
        }

        private void notifyDisconnected(Endpoint endpoint, String other) {
            if (!notified.add(endpoint.peerId + "\u0000" + other)) return;
            try {
                executor.execute(() -> endpoint.callListener().onDisconnected(other, "call ended"));
            } catch (RuntimeException ignored) {
                // executor shut down
            }
        }
    }
}
