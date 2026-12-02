package ai.bale.chess.transport;

import java.io.IOException;

/** Reliable, ordered, bidirectional message transport used by a chess match.
 *  Implementations deliver complete application payloads; stream framing and
 *  reassembly belong to the implementation (see {@link FramedChannel} and
 *  {@link FrameCodec}).
 *
 *  <p>The Android implementation maps this to one QUIC bidirectional stream
 *  over the existing Bale call. The in-memory loopback implementation is for
 *  JVM tests only and is always labelled as such.</p>
 *
 *  <p>Implementations must invoke {@link Listener#onClosed(String)} exactly
 *  once per channel and must not deliver frames after that callback.</p> */
public interface ReliableChannel extends AutoCloseable {
    void send(byte[] payload) throws IOException;

    void setListener(Listener listener);

    boolean isOpen();

    @Override void close();

    interface Listener {
        void onFrame(byte[] payload);

        void onClosed(String reason);

        /** Framing or protocol violation detected below the session layer.
         *  The channel is closed after this callback. */
        default void onProtocolError(String message) {}
    }
}
