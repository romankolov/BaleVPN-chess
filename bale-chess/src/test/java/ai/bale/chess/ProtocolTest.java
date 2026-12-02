package ai.bale.chess;

import ai.bale.chess.chess.GameServer;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.protocol.MessageType;
import ai.bale.chess.protocol.ProtocolCodec;
import ai.bale.chess.protocol.ProtocolException;
import ai.bale.chess.protocol.ProtocolMessage;
import ai.bale.chess.protocol.SnapshotCodec;
import ai.bale.chess.transport.FrameCodec;
import ai.bale.chess.transport.FramedChannel;
import ai.bale.chess.transport.LoopbackByteStream;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Framing, envelope and snapshot codec tests. No transport beyond in-memory
 *  byte streams. */
public class ProtocolTest {
    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test public void frameDecoderHandlesEverySplitPointAndCoalescing() throws Exception {
        byte[] one = FrameCodec.encode(utf8("first"));
        byte[] two = FrameCodec.encode(new byte[65536]);
        byte[] both = new byte[one.length + two.length];
        System.arraycopy(one, 0, both, 0, one.length);
        System.arraycopy(two, 0, both, one.length, two.length);

        for (int split = 0; split <= both.length; split += 61) {
            FrameCodec.Decoder decoder = new FrameCodec.Decoder();
            List<byte[]> frames = new ArrayList<>();
            frames.addAll(decoder.accept(both, 0, split));
            frames.addAll(decoder.accept(both, split, both.length - split));
            assertEquals("split at " + split, 2, frames.size());
            assertArrayEquals(utf8("first"), frames.get(0));
            assertEquals(65536, frames.get(1).length);
            assertFalse(decoder.isFailed());
        }
    }

    @Test public void frameDecoderRejectsInvalidLengthsAndStaysFailed() throws Exception {
        for (int length : new int[]{0, -1, 65537, Integer.MAX_VALUE}) {
            FrameCodec.Decoder decoder = new FrameCodec.Decoder();
            byte[] header = java.nio.ByteBuffer.allocate(4).putInt(length).array();
            try {
                decoder.accept(header);
                fail("accepted length " + length);
            } catch (ai.bale.chess.transport.ProtocolException expected) {
                assertTrue(decoder.isFailed());
            }
            try {
                decoder.accept(utf8("x"));
                fail("failed decoder accepted more input");
            } catch (ai.bale.chess.transport.ProtocolException expected) {
                // expected
            }
        }
        try {
            FrameCodec.encode(new byte[0]);
            fail("empty payload");
        } catch (ai.bale.chess.transport.ProtocolException expected) {
            // expected
        }
    }

    @Test public void framedChannelHandlesPartialReadsAndCoalescedFrames() throws Exception {
        LoopbackByteStream[] streams = LoopbackByteStream.pair(2);
        FramedChannel receiver = new FramedChannel(streams[0]);
        BlockingQueue<byte[]> received = new LinkedBlockingQueue<>();
        receiver.setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { received.add(payload); }
            @Override public void onClosed(String reason) { }
        });
        receiver.start();
        // Write two frames in a single raw stream write: the reader must split them.
        byte[] a = FrameCodec.encode(utf8("alpha"));
        byte[] b = FrameCodec.encode(utf8("beta"));
        byte[] both = new byte[a.length + b.length];
        System.arraycopy(a, 0, both, 0, a.length);
        System.arraycopy(b, 0, both, a.length, b.length);
        streams[1].write(both);
        assertArrayEquals(utf8("alpha"), received.poll(5, TimeUnit.SECONDS));
        assertArrayEquals(utf8("beta"), received.poll(5, TimeUnit.SECONDS));
        receiver.close();
    }

    @Test public void framedChannelRejectsOversizedFrameWithProtocolError() throws Exception {
        LoopbackByteStream[] streams = LoopbackByteStream.pair(4096);
        FramedChannel receiver = new FramedChannel(streams[0]);
        AtomicReference<String> protocolError = new AtomicReference<>();
        CountDownLatch closed = new CountDownLatch(1);
        receiver.setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { }
            @Override public void onClosed(String reason) { closed.countDown(); }
            @Override public void onProtocolError(String message) { protocolError.set(message); }
        });
        receiver.start();
        streams[1].write(java.nio.ByteBuffer.allocate(4).putInt(65537).array());
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertNotNull(protocolError.get());
        assertFalse(receiver.isOpen());
        try {
            receiver.send(utf8("x"));
            fail("closed channel accepted a send");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test public void framedChannelBuffersFramesUntilListenerAttaches() throws Exception {
        LoopbackByteStream[] streams = LoopbackByteStream.pair(4096);
        streams[1].write(FrameCodec.encode(utf8("early")));
        FramedChannel receiver = new FramedChannel(streams[0]);
        receiver.start();
        Thread.sleep(50);
        BlockingQueue<byte[]> received = new LinkedBlockingQueue<>();
        receiver.setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { received.add(payload); }
            @Override public void onClosed(String reason) { }
        });
        assertArrayEquals(utf8("early"), received.poll(5, TimeUnit.SECONDS));
        receiver.close();
    }

    @Test public void envelopeToleratesOptionalFieldsAndRejectsBadVersions() throws Exception {
        ProtocolMessage message = ProtocolCodec.decode(utf8(
                "{\"v\":1,\"type\":\"hello\",\"seq\":7,\"future\":{\"a\":1},\"n\":null}"));
        assertEquals(MessageType.HELLO, message.type());
        assertEquals(7, message.seq());
        assertTrue(message.payload().has("future"));

        for (String bad : new String[]{
                "{\"v\":2,\"type\":\"hello\",\"seq\":1}",
                "{\"v\":0,\"type\":\"hello\",\"seq\":1}",
                "{\"v\":1.5,\"type\":\"hello\",\"seq\":1}",
                "{\"v\":1,\"type\":\"hello\"}",
                "{\"v\":1,\"type\":\"hello\",\"seq\":0}",
                "{\"v\":1,\"type\":\"\",\"seq\":1}",
                "{\"v\":1,\"type\":\"hello\",\"seq\":1} {}",
                "[]"}) {
            try {
                ProtocolCodec.decode(utf8(bad));
                fail("accepted " + bad);
            } catch (ProtocolException expected) {
                // expected
            }
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("v", 9);
        try {
            ProtocolCodec.encode(new ProtocolMessage(1, MessageType.HELLO, null, 1, payload));
            fail("payload must not redefine the envelope");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test public void snapshotRoundTripIsExactAndStrict() throws Exception {
        GameServer server = new GameServer("game", PlayerColor.BLACK, "host", "joiner");
        assertTrue(server.applyMove(PlayerColor.WHITE, 1, "e2e4", null, null).accepted());
        server.chatCursor("12");
        GameSnapshot original = server.snapshot();
        JsonObject encoded = SnapshotCodec.encode(original);
        GameSnapshot decoded = SnapshotCodec.decode("game", encoded);

        assertEquals(original.fen(), decoded.fen());
        assertEquals(original.ply(), decoded.ply());
        assertEquals(original.stateHash(), decoded.stateHash());
        assertEquals(original.moveHistoryUci(), decoded.moveHistoryUci());
        assertEquals(original.turn(), decoded.turn());
        assertEquals(original.lastMoveUci(), decoded.lastMoveUci());
        assertEquals(original.chatCursor(), decoded.chatCursor());
        assertEquals(original.hostColor(), decoded.hostColor());
        assertEquals(original.whiteName(), decoded.whiteName());
        assertEquals(original.blackName(), decoded.blackName());
        assertEquals(original.reason(), decoded.reason());
        assertEquals(original.winner(), decoded.winner());

        // Unknown optional fields are ignored, as documented.
        JsonObject extra = encoded.deepCopy();
        extra.addProperty("futureField", "ignored");
        assertEquals(original.fen(), SnapshotCodec.decode("game", extra).fen());

        // Wrong envelope game id, missing fields, wrong types and inconsistent
        // history are all rejected.
        try {
            SnapshotCodec.decode("other", encoded);
            fail("foreign game id accepted");
        } catch (ProtocolException expected) {
            // expected
        }
        for (String field : new String[]{"fen", "ply", "turn", "inCheck", "gameOver",
                "winner", "moveHistoryUci", "stateHash", "hostColor", "whiteName", "blackName"}) {
            JsonObject broken = encoded.deepCopy();
            broken.remove(field);
            try {
                SnapshotCodec.decode("game", broken);
                fail("missing " + field + " accepted");
            } catch (ProtocolException expected) {
                // expected
            }
        }
        JsonObject wrongType = encoded.deepCopy();
        wrongType.addProperty("ply", "3");
        try {
            SnapshotCodec.decode("game", wrongType);
            fail("string ply accepted");
        } catch (ProtocolException expected) {
            // expected
        }
        JsonObject shortHistory = encoded.deepCopy();
        shortHistory.add("moveHistoryUci", new com.google.gson.JsonArray());
        try {
            SnapshotCodec.decode("game", shortHistory);
            fail("history/ply mismatch accepted");
        } catch (ProtocolException expected) {
            // expected
        }
        JsonObject badTurn = encoded.deepCopy();
        badTurn.addProperty("turn", "GREEN");
        try {
            SnapshotCodec.decode("game", badTurn);
            fail("unknown colour accepted");
        } catch (ProtocolException expected) {
            // expected
        }
    }

    @Test public void unknownOptionalMessageTypesAreIgnoredByTheSession() throws Exception {
        ai.bale.chess.transport.LoopbackChannel[] channels =
                ai.bale.chess.transport.LoopbackChannel.pair();
        BlockingQueue<ai.bale.chess.session.MatchSession.State> states = new LinkedBlockingQueue<>();
        channels[1].setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { }
            @Override public void onClosed(String reason) { }
        });
        ai.bale.chess.session.MatchSession host = new ai.bale.chess.session.MatchSession(
                ai.bale.chess.session.MatchSession.Role.HOST, "h", "Host", "j", channels[0],
                new ai.bale.chess.session.MatchSession.Listener() {
                    @Override public void onState(ai.bale.chess.session.MatchSession.State s) {
                        states.add(s);
                    }
                });
        try {
            host.start().get(5, TimeUnit.SECONDS);
            JsonObject hello = new JsonObject();
            hello.addProperty("peerId", "j");
            hello.addProperty("playerName", "Joiner");
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.HELLO, null, 1, hello)));
            assertEquals(ai.bale.chess.session.MatchSession.State.IN_GAME,
                    states.poll(5, TimeUnit.SECONDS));
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, "future_optional_type", host.snapshot().gameId(), 2,
                            new JsonObject())));
            Thread.sleep(100);
            assertEquals(ai.bale.chess.session.MatchSession.State.IN_GAME, host.state());
        } finally {
            host.close();
        }
    }
}
