package ai.bale.chess.transport;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;

/** Applies the wire framing (4-byte big-endian length prefix, 64 KiB cap) on
 *  top of a raw {@link ByteStream}. Handles partial reads and coalesced frames
 *  through {@link FrameCodec.Decoder}.
 *
 *  <p>One reader thread per channel. Frames that arrive before a listener is
 *  installed are buffered (bounded) so a session can attach its listener after
 *  the transport is already delivering.</p> */
public final class FramedChannel implements ReliableChannel {
    private static final int EARLY_FRAME_LIMIT = 32;
    private static final int READ_BUFFER = 8 * 1024;

    private final ByteStream stream;
    private final Object writeLock = new Object();
    private final Object stateLock = new Object();
    private final ArrayDeque<byte[]> early = new ArrayDeque<>();
    private volatile Listener listener;
    private volatile boolean open = true;
    private volatile boolean closedNotified;
    private volatile String closeReason;
    private Thread reader;

    public FramedChannel(ByteStream stream) {
        if (stream == null) throw new IllegalArgumentException("stream required");
        this.stream = stream;
    }

    /** Starts the reader thread. Idempotent. */
    public void start() {
        synchronized (stateLock) {
            if (reader != null || !open) return;
            reader = new Thread(this::readLoop, "bale-chess-framed-reader");
            reader.setDaemon(true);
            reader.start();
        }
    }

    @Override public void send(byte[] payload) throws IOException {
        if (payload == null) throw new IOException("null payload");
        final byte[] frame;
        try {
            frame = FrameCodec.encode(payload);
        } catch (ProtocolException ex) {
            throw new IOException("invalid frame: " + ex.getMessage(), ex);
        }
        synchronized (writeLock) {
            if (!open) throw new IOException("channel closed");
            stream.write(frame);
        }
    }

    @Override public void setListener(Listener listener) {
        this.listener = listener;
        if (listener == null) return;
        while (true) {
            byte[] next;
            synchronized (stateLock) {
                next = early.pollFirst();
            }
            if (next == null) return;
            deliver(listener, next);
        }
    }

    @Override public boolean isOpen() {
        return open;
    }

    @Override public void close() {
        closeInternal("closed", true);
    }

    private void readLoop() {
        FrameCodec.Decoder decoder = new FrameCodec.Decoder();
        byte[] buffer = new byte[READ_BUFFER];
        String reason = "stream closed";
        try {
            while (open) {
                int read = stream.read(buffer);
                if (read < 0) {
                    reason = "peer closed";
                    break;
                }
                if (read == 0) continue;
                List<byte []> frames = decoder.accept(buffer, 0, read);
                for (byte[] frame : frames) deliverOrBuffer(frame);
            }
        } catch (ProtocolException ex) {
            Listener target = listener;
            if (target != null) target.onProtocolError(ex.getMessage());
            closeInternal("protocol error: " + ex.getMessage(), false);
            return;
        } catch (IOException ex) {
            reason = "transport error";
        } catch (RuntimeException ex) {
            reason = "reader failure";
        }
        closeInternal(reason, false);
    }

    private void deliverOrBuffer(byte[] frame) {
        Listener target = listener;
        if (target != null) {
            deliver(target, frame);
            return;
        }
        synchronized (stateLock) {
            if (early.size() >= EARLY_FRAME_LIMIT) {
                // A silent peer must not be able to pin memory.
                early.clear();
                open = false;
                return;
            }
            early.addLast(frame);
        }
    }

    private void deliver(Listener target, byte[] frame) {
        try {
            target.onFrame(frame);
        } catch (RuntimeException ex) {
            closeInternal("listener failure", false);
        }
    }

    private void closeInternal(String reason, boolean closeStream) {
        Listener target = null;
        boolean announce = false;
        synchronized (stateLock) {
            open = false;
            if (closeReason == null) closeReason = reason;
            if (!closedNotified) {
                closedNotified = true;
                target = listener;
                announce = true;
            }
        }
        if (closeStream) {
            try {
                stream.close();
            } catch (RuntimeException ignored) {
                // closing twice is fine
            }
        }
        if (announce && target != null) target.onClosed(closeReason);
    }

    /** Reason supplied to the last close; mainly for diagnostics/tests. */
    public String closeReason() {
        return closeReason;
    }
}
