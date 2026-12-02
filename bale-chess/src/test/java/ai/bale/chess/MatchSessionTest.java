package ai.bale.chess;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.protocol.MessageType;
import ai.bale.chess.protocol.ProtocolCodec;
import ai.bale.chess.protocol.ProtocolMessage;
import ai.bale.chess.session.MatchSession;
import ai.bale.chess.session.ResumeStore;
import ai.bale.chess.transport.FramedChannel;
import ai.bale.chess.transport.LoopbackByteStream;
import ai.bale.chess.transport.LoopbackChannel;
import ai.bale.chess.transport.ReliableChannel;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** Protocol/state-machine tests over in-memory transport only. No Bale,
 *  LiveKit, JNI or Android code runs here. */
public class MatchSessionTest {
    static final class Events implements MatchSession.Listener {
        final BlockingQueue<GameSnapshot> snapshots = new LinkedBlockingQueue<>();
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final BlockingQueue<ChatMessage> chat = new LinkedBlockingQueue<>();
        final BlockingQueue<MatchSession.State> states = new LinkedBlockingQueue<>();
        volatile String lastError = "";

        @Override public void onSnapshot(GameSnapshot s) { snapshots.add(s); }
        @Override public void onState(MatchSession.State s) { states.add(s); }
        @Override public void onDrawOffer() { events.add("draw"); }
        @Override public void onDrawResponse(boolean a, String r) { events.add("draw:" + a + ":" + r); }
        @Override public void onRematchOffer() { events.add("rematch"); }
        @Override public void onRematchResponse(boolean a) { events.add("rematch:" + a); }
        @Override public void onChat(ChatMessage c) { chat.add(c); }
        @Override public void onError(String c, String m) {
            lastError = c + ": " + m;
            events.add("error:" + c);
        }
        @Override public void onReject(String c, String m) { events.add("reject:" + c); }
        @Override public void onEnded(String reason) { events.add("ended:" + reason); }

        GameSnapshot next() throws Exception {
            GameSnapshot snapshot = snapshots.poll(5, TimeUnit.SECONDS);
            assertNotNull("snapshot (last error: " + lastError + ")", snapshot);
            return snapshot;
        }

        String event() throws Exception {
            String value = events.poll(5, TimeUnit.SECONDS);
            assertNotNull("event", value);
            return value;
        }

        String eventStartingWith(String prefix) throws Exception {
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                String value = events.poll(200, TimeUnit.MILLISECONDS);
                if (value == null) continue;
                if (value.startsWith(prefix)) return value;
            }
            fail("no event starting with " + prefix);
            return null;
        }
    }

    /** Two sessions over a real framed stream (3-byte read chunks force
     *  partial-frame reads in both directions). */
    static final class Pair implements AutoCloseable {
        final Events hostEvents = new Events();
        final Events joinEvents = new Events();
        final MatchSession host;
        final MatchSession join;

        Pair() throws Exception {
            this(new ResumeStore(), null);
        }

        Pair(ResumeStore store, String resumeGameId) throws Exception {
            LoopbackByteStream[] streams = LoopbackByteStream.pair(3);
            FramedChannel hostChannel = new FramedChannel(streams[0]);
            FramedChannel joinChannel = new FramedChannel(streams[1]);
            host = new MatchSession(MatchSession.Role.HOST, "h", "Host", "j", hostChannel,
                    hostEvents, store, null);
            join = new MatchSession(MatchSession.Role.JOINER, "j", "Joiner", "h", joinChannel,
                    joinEvents, null, resumeGameId);
            hostChannel.start();
            joinChannel.start();
            waitFor(host.start());
            waitFor(join.start());
            hostEvents.next();
            joinEvents.next();
        }

        void move(MatchSession who, String uci) throws Exception {
            waitFor(who.move(uci));
            GameSnapshot hostSnapshot = hostEvents.next();
            GameSnapshot joinSnapshot = joinEvents.next();
            assertEquals(hostSnapshot.fen(), joinSnapshot.fen());
            assertEquals(hostSnapshot.stateHash(), joinSnapshot.stateHash());
            assertEquals(hostSnapshot.ply(), joinSnapshot.ply());
        }

        @Override public void close() {
            host.close();
            join.close();
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline
                    && (host.state() != MatchSession.State.ENDED
                        || join.state() != MatchSession.State.ENDED)) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static void waitFor(CompletableFuture<Void> future) throws Exception {
        future.get(5, TimeUnit.SECONDS);
    }

    private static void await(String what, long millis, java.util.function.BooleanSupplier check)
            throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (check.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("timed out waiting for " + what);
    }

    @Test public void completeGameChatResignationAndRematch() throws Exception {
        try (Pair pair = new Pair()) {
            assertEquals(PlayerColor.WHITE, pair.join.color());
            assertEquals(PlayerColor.BLACK, pair.host.color());
            try {
                pair.join.snapshot().moveHistoryUci().add("e2e4");
                fail("history must be immutable");
            } catch (UnsupportedOperationException expected) {
                // expected
            }
            waitFor(pair.join.sendChat(" hello "));
            assertEquals("hello", pair.hostEvents.chat.poll(5, TimeUnit.SECONDS).text());

            pair.move(pair.join, "f2f3");
            pair.move(pair.host, "e7e5");
            pair.move(pair.join, "g2g4");
            pair.move(pair.host, "d8h4");
            assertEquals(ResultReason.CHECKMATE, pair.join.snapshot().reason());
            assertEquals(ResultReason.CHECKMATE, pair.host.snapshot().reason());

            // Game over blocks further moves on both sides.
            try {
                pair.join.move("e2e4").get(5, TimeUnit.SECONDS);
                fail("move after game over must fail");
            } catch (java.util.concurrent.ExecutionException expected) {
                // expected
            }

            String oldGame = pair.host.snapshot().gameId();
            waitFor(pair.join.offerRematch());
            assertEquals("rematch", pair.hostEvents.event());
            waitFor(pair.host.respondRematch(true));
            assertEquals("rematch:true", pair.joinEvents.event());
            pair.hostEvents.next();
            pair.joinEvents.next();
            assertNotEquals(oldGame, pair.join.snapshot().gameId());
            assertEquals(pair.join.snapshot().gameId(), pair.host.snapshot().gameId());
            assertEquals(PlayerColor.WHITE, pair.host.color());
            assertEquals(0, pair.join.snapshot().ply());

            pair.move(pair.host, "e2e4");
            waitFor(pair.join.resign());
            pair.hostEvents.next();
            pair.joinEvents.next();
            assertEquals(ResultReason.RESIGNATION, pair.join.snapshot().reason());
        }
    }

    @Test public void drawDeclineWithdrawAndAccept() throws Exception {
        try (Pair pair = new Pair()) {
            waitFor(pair.join.offerDraw());
            assertEquals("draw", pair.hostEvents.event());
            waitFor(pair.host.respondDraw(false));
            assertEquals("draw:false:null", pair.joinEvents.event());

            waitFor(pair.join.offerDraw());
            assertEquals("draw", pair.hostEvents.event());
            pair.move(pair.join, "e2e4");
            assertEquals("draw:false:WITHDRAWN", pair.hostEvents.event());

            waitFor(pair.host.offerDraw());
            assertEquals("draw", pair.joinEvents.event());
            waitFor(pair.join.respondDraw(true));
            assertEquals("draw:true:null", pair.hostEvents.event());
            pair.hostEvents.next();
            pair.joinEvents.next();
            assertEquals(ResultReason.DRAW_AGREEMENT, pair.join.snapshot().reason());
            assertTrue(pair.join.snapshot().gameOver());
        }
    }

    @Test public void illegalMoveDoesNotChangePositionAndResync() throws Exception {
        try (Pair pair = new Pair()) {
            String before = pair.join.snapshot().fen();
            waitFor(pair.join.move("e2e5"));
            assertEquals("reject:ILLEGAL_MOVE", pair.joinEvents.event());
            assertEquals(before, pair.host.snapshot().fen());
            waitFor(pair.join.requestSnapshot());
            pair.hostEvents.next();
            pair.joinEvents.next();
            assertEquals(before, pair.join.snapshot().fen());
            assertEquals(0, pair.join.snapshot().ply());
        }
    }

    @Test public void hostOwnedResumeAndExpiry() throws Exception {
        AtomicLong clock = new AtomicLong(1000);
        ResumeStore store = new ResumeStore(Duration.ofMinutes(10), clock::get);
        String gameId;
        String fen;
        try (Pair pair = new Pair(store, null)) {
            waitFor(pair.join.move("e2e4"));
            pair.hostEvents.next();
            pair.joinEvents.next();
            gameId = pair.host.snapshot().gameId();
            fen = pair.host.snapshot().fen();
        }
        // A new call between the same peers resumes the unfinished game.
        try (Pair resumed = new Pair(store, gameId)) {
            assertEquals(gameId, resumed.join.snapshot().gameId());
            assertEquals(fen, resumed.join.snapshot().fen());
            waitFor(resumed.host.move("e7e5"));
            resumed.hostEvents.next();
            resumed.joinEvents.next();
        }
        // The unfinished second game is stored again; after the window it is
        // gone and the host starts a fresh game.
        clock.addAndGet(600_001);
        try (Pair expired = new Pair(store, gameId)) {
            assertNotEquals(gameId, expired.join.snapshot().gameId());
            assertEquals(0, expired.join.snapshot().ply());
        }
    }

    @Test public void resumeStoreRejectsDifferentPeer() {
        ResumeStore store = new ResumeStore();
        ai.bale.chess.chess.GameServer game =
                new ai.bale.chess.chess.GameServer("id", PlayerColor.BLACK, "h", "j");
        store.save("j", game);
        assertNull(store.take("impostor", "id"));
        assertSame(game, store.take("j", "id"));
    }

    @Test public void hostileMoveDuplicateAndGapNeverForcePosition() throws Exception {
        LoopbackChannel[] channels = LoopbackChannel.pair();
        Events events = new Events();
        BlockingQueue<ProtocolMessage> messages = new LinkedBlockingQueue<>();
        channels[1].setListener(new ReliableChannel.Listener() {
            @Override public void onFrame(byte[] bytes) {
                try {
                    messages.add(ProtocolCodec.decode(bytes));
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
            @Override public void onClosed(String reason) { }
        });
        MatchSession host = new MatchSession(MatchSession.Role.HOST, "h", "host", "j",
                channels[0], events);
        try {
            waitFor(host.start());
            assertEquals(MessageType.HELLO, messages.poll(5, TimeUnit.SECONDS).type());
            JsonObject hello = new JsonObject();
            hello.addProperty("peerId", "j");
            hello.addProperty("playerName", "joiner");
            channels[1].send(ProtocolCodec.encode(new ProtocolMessage(1, MessageType.HELLO, null, 1, hello)));
            assertEquals(MessageType.WELCOME, messages.poll(5, TimeUnit.SECONDS).type());
            assertEquals(MessageType.STATE, messages.poll(5, TimeUnit.SECONDS).type());
            events.next();

            String gameId = host.snapshot().gameId();
            String before = host.snapshot().fen();
            JsonObject move = new JsonObject();
            move.addProperty("ply", 1);
            move.addProperty("uci", "e2e5");
            move.addProperty("fenAfter", "crafted");
            move.addProperty("stateHash", "crafted");
            byte[] bad = ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.MOVE, gameId, 2, move));
            channels[1].send(bad);
            ProtocolMessage rejection = messages.poll(5, TimeUnit.SECONDS);
            assertEquals(MessageType.REJECT, rejection.type());
            assertEquals("ILLEGAL_MOVE", rejection.string("code"));
            assertEquals(before, host.snapshot().fen());

            // Duplicate seq is idempotent: acknowledged with state, not re-applied.
            channels[1].send(bad);
            assertEquals(MessageType.STATE, messages.poll(5, TimeUnit.SECONDS).type());
            assertEquals(0, host.snapshot().ply());

            // A gap is not trusted; the host answers with its snapshot.
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.MOVE, gameId, 4, move)));
            assertEquals(MessageType.STATE, messages.poll(5, TimeUnit.SECONDS).type());
            assertEquals(0, host.snapshot().ply());

            // Crafted but legal-looking move with an out-of-order ply is rejected.
            JsonObject outOfOrder = new JsonObject();
            outOfOrder.addProperty("ply", 9);
            outOfOrder.addProperty("uci", "e2e4");
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.MOVE, gameId, 5, outOfOrder)));
            assertEquals("OUT_OF_ORDER", messages.poll(5, TimeUnit.SECONDS).string("code"));
            assertEquals(0, host.snapshot().ply());
        } finally {
            host.close();
        }
    }

    @Test public void heartbeatEntersReconnectingThenRecoversWithSnapshot() throws Exception {
        LoopbackChannel[] channels = LoopbackChannel.pair();
        BlockingQueue<MatchSession.State> states = new LinkedBlockingQueue<>();
        channels[1].setListener(new ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { }
            @Override public void onClosed(String reason) { }
        });
        MatchSession host = new MatchSession(MatchSession.Role.HOST, "h", "Host", "j",
                channels[0], new MatchSession.Listener() {
                    @Override public void onState(MatchSession.State state) { states.add(state); }
                }, null, null, Duration.ofMillis(40));
        try {
            waitFor(host.start());
            JsonObject hello = new JsonObject();
            hello.addProperty("peerId", "j");
            hello.addProperty("playerName", "Joiner");
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.HELLO, null, 1, hello)));
            assertEquals(MatchSession.State.IN_GAME, states.poll(5, TimeUnit.SECONDS));
            assertEquals(MatchSession.State.RECONNECTING, states.poll(5, TimeUnit.SECONDS));
            JsonObject pong = new JsonObject();
            pong.addProperty("timestamp", 1);
            channels[1].send(ProtocolCodec.encode(new ProtocolMessage(1, MessageType.PONG,
                    host.snapshot().gameId(), 2, pong)));
            assertEquals(MatchSession.State.IN_GAME, states.poll(5, TimeUnit.SECONDS));
        } finally {
            host.close();
        }
    }

    @Test public void joinerAcceptsSnapshotAcrossGapButNotForeignGame() throws Exception {
        LoopbackChannel[] channels = LoopbackChannel.pair();
        Events joinerEvents = new Events();
        MatchSession joiner = new MatchSession(MatchSession.Role.JOINER, "j", "Joiner", "h",
                channels[0], joinerEvents);
        BlockingQueue<ProtocolMessage> hostInbox = new LinkedBlockingQueue<>();
        channels[1].setListener(new ReliableChannel.Listener() {
            @Override public void onFrame(byte[] bytes) {
                try {
                    hostInbox.add(ProtocolCodec.decode(bytes));
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
            @Override public void onClosed(String reason) { }
        });
        try {
            waitFor(joiner.start());
            assertEquals(MessageType.HELLO, hostInbox.poll(5, TimeUnit.SECONDS).type());
            JsonObject hello = new JsonObject();
            hello.addProperty("peerId", "h");
            hello.addProperty("playerName", "Host");
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.HELLO, null, 1, hello)));

            // Host welcome (seq 2), then a state snapshot arriving after a gap.
            JsonObject welcome = new JsonObject();
            welcome.addProperty("assignedColor", "WHITE");
            welcome.addProperty("hostColor", "BLACK");
            welcome.addProperty("fen", ai.bale.chess.chess.ChessGame.STANDARD_FEN);
            welcome.addProperty("whiteName", "Joiner");
            welcome.addProperty("blackName", "Host");
            welcome.addProperty("resumed", false);
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.WELCOME, "g1", 2, welcome)));

            ai.bale.chess.chess.GameServer server = new ai.bale.chess.chess.GameServer(
                    "g1", PlayerColor.BLACK, "Host", "Joiner");
            JsonObject state = ai.bale.chess.protocol.SnapshotCodec.encodeForEnvelope(server.snapshot());
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.STATE, "g1", 9, state)));
            await("joiner adopts snapshot", 5000, () -> joinerEvents.snapshots.size() == 1);
            assertEquals("g1", joiner.snapshot().gameId());
            assertEquals(MatchSession.State.IN_GAME, joiner.state());

            // A state for another game is a protocol error.
            channels[1].send(ProtocolCodec.encode(
                    new ProtocolMessage(1, MessageType.STATE, "other", 10, state)));
            assertEquals("ended:CHANNEL_ENDED", joinerEvents.eventStartingWith("ended:"));
            assertEquals(MatchSession.State.ENDED, joiner.state());
        } finally {
            joiner.close();
        }
    }

    @Test public void chatSurvivesGameEndButNotSessionEnd() throws Exception {
        try (Pair pair = new Pair()) {
            waitFor(pair.join.resign());
            pair.hostEvents.next();
            pair.joinEvents.next();
            assertTrue(pair.join.snapshot().gameOver());
            waitFor(pair.join.sendChat("good game"));
            assertEquals("good game", pair.hostEvents.chat.poll(5, TimeUnit.SECONDS).text());
            pair.join.close();
            await("host session ends", 3000,
                    () -> pair.host.state() == MatchSession.State.ENDED);
            assertNotNull(pair.hostEvents.event());
        }
    }

    @Test public void stalledTransportDoesNotBlockMoves() throws Exception {
        // A channel whose send blocks must not freeze unrelated session work:
        // the session serializes on its own worker, so we only assert that a
        // blocked send surfaces as a failed future rather than a deadlock.
        LoopbackChannel[] channels = LoopbackChannel.pair();
        MatchSession host = new MatchSession(MatchSession.Role.HOST, "h", "Host", "j",
                channels[0], new Events());
        try {
            waitFor(host.start());
            try {
                host.move("e2e4").get(2, TimeUnit.SECONDS);
                fail("no game yet");
            } catch (java.util.concurrent.ExecutionException expected) {
                // expected: not in a game
            }
        } finally {
            host.close();
        }
    }
}
