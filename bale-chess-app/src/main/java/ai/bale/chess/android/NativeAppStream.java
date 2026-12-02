package ai.bale.chess.android;

import ai.bale.chess.transport.ReliableChannel;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Dedicated QUIC application stream. Open and send may block: call only on
 * worker threads. A reader thread delivers full framed messages to the core.
 * The native handle is not a socket and does not enable NAT/TUN/SOCKS. */
public final class NativeAppStream implements ReliableChannel {
    static { System.loadLibrary("lktunnel_jni"); }
    private final long handle;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private volatile Listener listener;

    private NativeAppStream(long handle) { this.handle = handle; }

    /** A connected manager-provided tunnel handle; role is fixed natively. */
    public static NativeAppStream open(long tunnelHandle, long timeoutMillis) throws IOException {
        long handle = nativeOpen(tunnelHandle, timeoutMillis);
        if (handle == 0) throw new IOException("could not open application stream");
        return new NativeAppStream(handle);
    }

    @Override public void send(byte[] payload) throws IOException {
        if (!open.get()) throw new IOException("application stream closed");
        nativeSend(handle, payload);
    }

    @Override public void setListener(Listener listener) {
        if (listener == null) throw new IllegalArgumentException("listener required");
        this.listener = listener;
        if (started.compareAndSet(false,true)) {
            Thread reader = new Thread(this::readLoop,"bale-chess-stream-reader");
            reader.setDaemon(true); reader.start();
        }
    }
    private void readLoop() {
        try {
            while (open.get()) {
                byte[] frame = nativeReceive(handle);
                if (frame == null) throw new IOException("stream closed");
                Listener target=listener;
                if (target!=null && open.get()) target.onFrame(frame);
            }
        } catch (IOException | RuntimeException failure) {
            closeWithReason("application stream closed");
        }
    }
    @Override public boolean isOpen() { return open.get(); }
    @Override public void close() { closeWithReason("closed"); }
    private void closeWithReason(String reason) {
        if (!open.compareAndSet(true,false)) return;
        nativeClose(handle);
        Listener target=listener; if(target!=null)target.onClosed(reason);
    }
    private static native long nativeOpen(long tunnelHandle,long timeoutMillis) throws IOException;
    private static native void nativeSend(long handle,byte[] payload) throws IOException;
    private static native byte[] nativeReceive(long handle) throws IOException;
    private static native void nativeClose(long handle);
}
