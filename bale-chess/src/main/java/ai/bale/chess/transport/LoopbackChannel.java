package ai.bale.chess.transport;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** In-memory channel for tests only, not a Bale connection. An executor can
 * have many workers; a single drain per receiver preserves delivery order. */
public final class LoopbackChannel implements ReliableChannel {
    private static final Listener NO_LISTENER = new Listener() {
        @Override public void onFrame(byte[] payload) {}
        @Override public void onClosed(String reason) {}
    };
    private final Executor deliveryExecutor;
    private final ArrayDeque<byte[]> inbox = new ArrayDeque<>();
    private volatile Listener listener = NO_LISTENER;
    private volatile boolean open = true;
    private boolean draining;
    private LoopbackChannel peer;

    private LoopbackChannel(Executor executor) { this.deliveryExecutor = executor; }
    public static LoopbackChannel[] pair(Executor executor) {
        LoopbackChannel a = new LoopbackChannel(executor), b = new LoopbackChannel(executor);
        a.peer = b; b.peer = a;
        return new LoopbackChannel[]{a, b};
    }
    public static LoopbackChannel[] pair() { return pair(null); }

    @Override public void send(byte[] payload) throws IOException {
        if (payload == null) throw new IOException("null payload");
        if (!open) throw new IOException("loopback channel closed");
        peer.enqueue(payload.clone());
    }

    private void enqueue(byte[] payload) throws IOException {
        boolean start;
        synchronized (this) {
            if (!open) throw new IOException("loopback channel closed");
            inbox.addLast(payload);
            start = !draining;
            if (start) draining = true;
        }
        if (start) {
            try {
                if (deliveryExecutor == null) drain();
                else deliveryExecutor.execute(this::drain);
            } catch (RejectedExecutionException ex) {
                synchronized (this) { inbox.clear(); draining = false; }
                throw new IOException("loopback executor rejected delivery", ex);
            }
        }
    }

    private void drain() {
        for (;;) {
            byte[] frame;
            synchronized (this) {
                if (!open || inbox.isEmpty()) { draining = false; return; }
                frame = inbox.removeFirst();
            }
            try { listener.onFrame(frame); }
            catch (RuntimeException ex) { close(); return; }
        }
    }

    @Override public void setListener(Listener listener) { this.listener = listener == null ? NO_LISTENER : listener; }
    @Override public boolean isOpen() { return open; }
    @Override public void close() {
        Listener own;
        synchronized (this) {
            if (!open) return;
            open = false; inbox.clear(); own = listener;
        }
        peer.closeFromPeer();
        own.onClosed("closed");
    }
    private void closeFromPeer() {
        Listener other;
        synchronized (this) {
            if (!open) return;
            open = false; inbox.clear(); other = listener;
        }
        other.onClosed("peer closed");
    }
}
