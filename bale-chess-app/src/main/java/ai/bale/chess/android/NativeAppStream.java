package ai.bale.chess.android;

import ai.bale.chess.transport.ByteStream;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Raw reliable byte stream over the QUIC application stream of an existing
 * Bale call (`lktunnel` {@code open_app_stream} on both peers).
 *
 * <p>Framing lives above this class: {@link ai.bale.chess.transport.FramedChannel}
 * adds the 4-byte big-endian length prefix and handles partial reads. Native
 * reads return whatever chunk is available (at most a few KiB), so this
 * adapter must be prepared for splits — it buffers the remainder.
 *
 * <p>Open/read/write block on the native call: use worker threads only. The
 * handle is an app-stream inside the call's tunnel, not a socket; no TUN, NAT,
 * SOCKS or IP forwarding is involved.
 */
public final class NativeAppStream implements ByteStream {

    static { System.loadLibrary("lktunnel_jni"); }

    private final long handle;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final Object readLock = new Object();
    private byte[] pending = new byte[0];
    private int pendingOffset;

    private NativeAppStream(long handle) { this.handle = handle; }

    /** Opens the application stream on a connected call's tunnel handle. */
    public static NativeAppStream open(long tunnelHandle, long timeoutMillis) throws IOException {
        if (tunnelHandle == 0L) throw new IllegalArgumentException("tunnel handle required");
        long stream = nativeOpen(tunnelHandle, timeoutMillis);
        if (stream == 0L) throw new IOException("could not open the application stream");
        return new NativeAppStream(stream);
    }

    @Override
    public int read(byte[] buffer) throws IOException {
        if (buffer == null || buffer.length == 0) {
            throw new IllegalArgumentException("buffer required");
        }
        synchronized (readLock) {
            while (true) {
                if (pendingOffset < pending.length) {
                    int count = Math.min(buffer.length, pending.length - pendingOffset);
                    System.arraycopy(pending, pendingOffset, buffer, 0, count);
                    pendingOffset += count;
                    return count;
                }
                if (!open.get()) return -1;
                byte[] chunk;
                try {
                    chunk = nativeReceive(handle);
                } catch (IOException failure) {
                    open.set(false);
                    throw failure;
                }
                if (chunk == null || chunk.length == 0) {
                    open.set(false);
                    return -1;
                }
                pending = chunk;
                pendingOffset = 0;
            }
        }
    }

    @Override
    public void write(byte[] data) throws IOException {
        if (data == null) throw new IllegalArgumentException("data required");
        if (data.length == 0) return;
        if (!open.get()) throw new IOException("application stream closed");
        nativeSend(handle, data);
    }

    @Override public boolean isOpen() { return open.get(); }

    @Override
    public void close() {
        if (open.compareAndSet(true, false)) nativeClose(handle);
    }

    private static native long nativeOpen(long tunnelHandle, long timeoutMillis) throws IOException;

    private static native void nativeSend(long handle, byte[] payload) throws IOException;

    private static native byte[] nativeReceive(long handle) throws IOException;

    private static native void nativeClose(long handle);
}
