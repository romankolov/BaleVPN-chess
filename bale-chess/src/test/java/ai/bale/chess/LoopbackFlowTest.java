package ai.bale.chess;

import ai.bale.chess.loopback.LoopbackCallNetwork;
import ai.bale.chess.loopback.LoopbackHarness;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.MatchSession;
import ai.bale.chess.session.ResumeStore;
import org.junit.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * Two-instance loopback games over the in-memory call network.
 *
 * <p><strong>Loopback only:</strong> these tests exercise the full session,
 * protocol and chess stack without Bale accounts. They are never evidence of
 * real Bale connectivity.</p>
 */
public class LoopbackFlowTest {
    private static void await(String what, long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("timed out waiting for " + what);
    }

    private static void startCall(LoopbackHarness.Peer caller, LoopbackHarness.Peer callee)
            throws Exception {
        caller.session().invite(caller.candidateFor(callee)).get(10, TimeUnit.SECONDS);
        await("both players in game", 10_000,
                () -> caller.session().state() == ChessSession.State.IN_GAME
                        && callee.session().state() == ChessSession.State.IN_GAME);
    }

    private static java.util.Set<String> texts(java.util.List<ai.bale.chess.chat.ChatMessage> chat) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (ai.bale.chess.chat.ChatMessage message : chat) out.add(message.text());
        return out;
    }

    private static void move(MatchSession session, String uci, int ply) throws Exception {
        // A real board only accepts a move once the position has caught up:
        // the UI renders from the snapshot, so wait for the mover's ply first.
        await("position before " + uci, 5_000,
                () -> session.snapshot() != null && session.snapshot().ply() == ply - 1);
        session.move(uci).get(5, TimeUnit.SECONDS);
        await("move " + uci, 5_000,
                () -> session.snapshot() != null && session.snapshot().ply() == ply);
    }

    @Test public void fullGameChatResignRematchAndPgn() throws Exception {
        try (LoopbackHarness harness = new LoopbackHarness()) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            LoopbackHarness.Peer alice = pair.a();
            LoopbackHarness.Peer bob = pair.b();
            startCall(alice, bob);
            assertEquals(MatchSession.Role.JOINER, alice.match().role());
            assertEquals(MatchSession.Role.HOST, bob.match().role());
            assertEquals(ai.bale.chess.model.PlayerColor.WHITE, alice.match().color());
            assertEquals(ai.bale.chess.model.PlayerColor.BLACK, bob.match().color());

            move(alice.match(), "e2e4", 1);
            move(bob.match(), "e7e5", 2);
            move(alice.match(), "g1f3", 3);
            move(bob.match(), "b8c6", 4);

            alice.match().sendChat("hello").get(5, TimeUnit.SECONDS);
            bob.match().sendChat("hi").get(5, TimeUnit.SECONDS);
            await("chat delivered", 5_000,
                    () -> bob.chat().size() == 2 && alice.chat().size() == 2);
            // Each sender's own sequence is ordered; interleaving between the
            // two senders is by arrival, so assert on the delivered set.
            assertEquals(new java.util.HashSet<>(java.util.Arrays.asList("hello", "hi")),
                    texts(bob.chat()));
            assertEquals(new java.util.HashSet<>(java.util.Arrays.asList("hello", "hi")),
                    texts(alice.chat()));

            String gameId = alice.snapshot().gameId();
            alice.match().resign().get(5, TimeUnit.SECONDS);
            await("resignation", 5_000,
                    () -> alice.snapshot().gameOver() && bob.snapshot().gameOver());
            assertEquals(ResultReason.RESIGNATION, alice.snapshot().reason());
            assertEquals(ai.bale.chess.model.Winner.BLACK, alice.snapshot().winner());

            String pgn = bob.match().pgn(java.time.LocalDate.of(2026, 1, 2))
                    .get(5, TimeUnit.SECONDS);
            assertTrue(pgn, pgn.contains("[White \"Alice\"]"));
            assertTrue(pgn, pgn.contains("[Black \"Bob\"]"));
            assertTrue(pgn, pgn.contains("[Result \"0-1\"]"));
            assertTrue(pgn, pgn.contains("1. e4 e5 2. Nf3 Nc6 0-1"));

            bob.match().offerRematch().get(5, TimeUnit.SECONDS);
            await("rematch offer", 5_000, () -> alice.signals().contains("rematch"));
            alice.match().respondRematch(true).get(5, TimeUnit.SECONDS);
            await("new game", 5_000,
                    () -> alice.snapshot() != null && !alice.snapshot().gameId().equals(gameId)
                            && alice.snapshot().ply() == 0 && bob.snapshot().ply() == 0);
            assertEquals("Bob", alice.snapshot().whiteName());
            assertEquals(ai.bale.chess.model.PlayerColor.BLACK, alice.match().color());
            move(bob.match(), "d2d4", 1);
            move(alice.match(), "d7d5", 2);
        }
    }

    @Test public void midCallDropEndsCleanlyAndNewCallResumes() throws Exception {
        ResumeStore store = new ResumeStore(Duration.ofMinutes(10), System::currentTimeMillis);
        String gameId;
        String fen;
        try (LoopbackHarness harness = new LoopbackHarness(new LoopbackCallNetwork(), store,
                true, Duration.ofSeconds(5))) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            startCall(pair.a(), pair.b());
            move(pair.a().match(), "e2e4", 1);
            move(pair.b().match(), "e7e5", 2);
            gameId = pair.b().snapshot().gameId();
            fen = pair.b().snapshot().fen();

            // Simulate a transport drop by closing the caller's session.
            pair.a().session().close();
            await("host session ends", 5_000,
                    () -> pair.b().session().state() == ChessSession.State.ENDED);
            assertEquals(ChessSession.State.ENDED, pair.a().session().state());
        }

        try (LoopbackHarness harness = new LoopbackHarness(new LoopbackCallNetwork(), store,
                true, Duration.ofSeconds(5))) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            pair.a().session().invite(pair.a().candidateFor(pair.b()), gameId)
                    .get(10, TimeUnit.SECONDS);
            await("resumed game", 10_000,
                    () -> pair.a().session().state() == ChessSession.State.IN_GAME
                            && pair.b().session().state() == ChessSession.State.IN_GAME);
            assertEquals(gameId, pair.a().snapshot().gameId());
            assertEquals(fen, pair.a().snapshot().fen());
            move(pair.a().match(), "g1f3", 3);
            move(pair.b().match(), "b8c6", 4);
        }
    }

    @Test public void resumeExpiresAndStartsFreshGame() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock =
                new java.util.concurrent.atomic.AtomicLong(1_000);
        ResumeStore store = new ResumeStore(Duration.ofMinutes(10), clock::get);
        String gameId;
        try (LoopbackHarness harness = new LoopbackHarness(new LoopbackCallNetwork(), store,
                true, Duration.ofSeconds(5))) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            startCall(pair.a(), pair.b());
            move(pair.a().match(), "d2d4", 1);
            gameId = pair.b().snapshot().gameId();
            pair.b().session().close();
            await("caller ends", 5_000,
                    () -> pair.a().session().state() == ChessSession.State.ENDED);
        }
        clock.addAndGet(Duration.ofMinutes(11).toMillis());
        try (LoopbackHarness harness = new LoopbackHarness(new LoopbackCallNetwork(), store,
                true, Duration.ofSeconds(5))) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            pair.a().session().invite(pair.a().candidateFor(pair.b()), gameId)
                    .get(10, TimeUnit.SECONDS);
            await("fresh game", 10_000,
                    () -> pair.a().session().state() == ChessSession.State.IN_GAME);
            assertNotEquals(gameId, pair.a().snapshot().gameId());
            assertEquals(0, pair.a().snapshot().ply());
        }
    }

    @Test public void declineEndsBothPeersWithoutGame() throws Exception {
        try (LoopbackHarness harness = new LoopbackHarness(new LoopbackCallNetwork(),
                new ResumeStore(), false, Duration.ofSeconds(10))) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            pair.a().session().invite(pair.a().candidateFor(pair.b()));
            await("incoming invitation", 5_000,
                    () -> pair.b().session().state() == ChessSession.State.RINGING_INCOMING);
            pair.b().session().respondIncoming(false).get(5, TimeUnit.SECONDS);
            await("caller ends", 5_000,
                    () -> pair.a().session().state() == ChessSession.State.ENDED);
            assertNull(pair.a().snapshot());
            assertEquals(ChessSession.State.ENDED, pair.b().session().state());
        }
    }

    @Test public void contactsExposeOnlyPlayers() {
        try (LoopbackHarness harness = new LoopbackHarness()) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            assertEquals(1, pair.a().session().contacts().list("").size());
            assertEquals("bob", pair.a().session().contacts().list("").get(0).peerId());
            assertTrue(pair.a().session().contacts().list("bob").size() == 1);
            assertTrue(pair.a().session().contacts().list("zzz").isEmpty());
        }
    }
}
