package ai.bale.chess.transport;

import java.io.IOException;

/** Raw reliable, ordered byte stream (one QUIC bidirectional stream). Framing
 *  is applied above this port by {@link FramedChannel}. Production: the JNI
 *  app-stream adapter. Tests: {@link LoopbackByteStream}. */
public interface ByteStream extends AutoCloseable {
    /** Read up to {@code buffer.length} bytes, blocking until at least one byte
     *  is available. Returns {@code -1} at end of stream. */
    int read(byte[] buffer) throws IOException;

    /** Write the complete array. Implementations either write everything or
     *  throw. */
    void write(byte[] data) throws IOException;

    boolean isOpen();

    @Override void close();
}
