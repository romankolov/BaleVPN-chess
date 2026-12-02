package ai.bale.chess.transport;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Four-byte big-endian length prefix followed by a bounded payload. */
public final class FrameCodec {
    public static final int MAX_PAYLOAD = 64 * 1024;
    private FrameCodec() {}

    public static byte[] encode(byte[] payload) throws ProtocolException {
        if (payload == null || payload.length == 0 || payload.length > MAX_PAYLOAD)
            throw new ProtocolException("invalid payload length");
        return ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
    }

    /** Incremental parser allocates at most one maximum-size incomplete frame,
     * even if the supplied read contains many coalesced frames. */
    public static final class Decoder {
        private final byte[] header = new byte[4];
        private int headerBytes;
        private byte[] payload;
        private int payloadBytes;
        private boolean failed;

        public List<byte[]> accept(byte[] data, int offset, int length) throws ProtocolException {
            if (failed) throw new ProtocolException("decoder is in failed state");
            if (data == null || offset < 0 || length < 0 || offset > data.length - length)
                throw new ProtocolException("invalid buffer range");
            List<byte[]> out = new ArrayList<>();
            int end = offset + length;
            while (offset < end) {
                if (payload == null) {
                    int n = Math.min(4 - headerBytes, end - offset);
                    System.arraycopy(data, offset, header, headerBytes, n);
                    offset += n;
                    headerBytes += n;
                    if (headerBytes < 4) continue;
                    int size = ByteBuffer.wrap(header).getInt();
                    if (size <= 0 || size > MAX_PAYLOAD) {
                        failed = true;
                        throw new ProtocolException("invalid frame length: " + size);
                    }
                    payload = new byte[size];
                    payloadBytes = 0;
                }
                int n = Math.min(payload.length - payloadBytes, end - offset);
                System.arraycopy(data, offset, payload, payloadBytes, n);
                offset += n;
                payloadBytes += n;
                if (payloadBytes == payload.length) {
                    out.add(payload);
                    payload = null;
                    headerBytes = 0;
                }
            }
            return out;
        }

        public List<byte[]> accept(byte[] data) throws ProtocolException {
            return accept(data, 0, data == null ? 0 : data.length);
        }
        public boolean isFailed() { return failed; }
    }
}
