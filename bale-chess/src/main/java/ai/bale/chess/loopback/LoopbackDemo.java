package ai.bale.chess.loopback;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.MatchSession;

import java.time.LocalDate;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Runnable loopback demonstration of two complete {@link ChessSession}
 * instances.
 *
 * <p><strong>LOOPBACK ONLY</strong> — both endpoints live in this JVM and the
 * call is simulated by {@link LoopbackCallNetwork}. This is not evidence of
 * real Bale connectivity.</p>
 *
 * <p>Run with {@code ./gradlew :bale-chess:loopbackDemo}.</p>
 */
public final class LoopbackDemo {
    private LoopbackDemo() {}

    public static void main(String[] args) throws Exception {
        System.out.println("Bale Chess loopback demo");
        System.out.println("  LOOPBACK ONLY: in-memory channels, NOT a Bale call.");
        try (LoopbackHarness harness = new LoopbackHarness()) {
            LoopbackHarness.PeerPair pair = harness.join("alice", "Alice", "bob", "Bob");
            LoopbackHarness.Peer alice = pair.a();
            LoopbackHarness.Peer bob = pair.b();

            System.out.println("Alice invites Bob (loopback call)…");
            alice.session().invite(alice.candidateFor(bob)).get(10, TimeUnit.SECONDS);
            await("both players in game", 10_000,
                    () -> alice.session().state() == ChessSession.State.IN_GAME
                            && bob.session().state() == ChessSession.State.IN_GAME);

            MatchSession white = alice.match();
            MatchSession black = bob.match();
            System.out.println("Roles: Alice=" + white.role() + " (" + white.color()
                    + "), Bob=" + black.role() + " (" + black.color() + ")");

            move(white, "e2e4", 1);
            move(black, "e7e5", 2);
            move(white, "g1f3", 3);
            move(black, "b8c6", 4);
            white.sendChat("good luck").get(5, TimeUnit.SECONDS);
            black.sendChat("you too — loopback only").get(5, TimeUnit.SECONDS);
            await("chat delivered", 5_000,
                    () -> !bob.chat().isEmpty() && !alice.chat().isEmpty());

            System.out.println("Moves: " + white.snapshot().moveHistoryUci());
            for (ChatMessage message : white.chat().history()) {
                System.out.println("  chat " + (message.outgoing() ? "->" : "<-") + " " + message.text());
            }

            String firstGame = white.snapshot().gameId();
            System.out.println("Alice resigns.");
            white.resign().get(5, TimeUnit.SECONDS);
            await("resignation reaches both peers", 5_000,
                    () -> gameOver(white.snapshot()) && gameOver(black.snapshot()));
            System.out.println("Result: " + white.snapshot().winner() + " by "
                    + white.snapshot().reason());
            System.out.println("PGN:\n" + black.match().pgn(LocalDate.now()).get(5, TimeUnit.SECONDS));

            System.out.println("Bob offers a rematch; Alice accepts.");
            black.offerRematch().get(5, TimeUnit.SECONDS);
            white.respondRematch(true).get(5, TimeUnit.SECONDS);
            await("new game with swapped colours", 5_000,
                    () -> white.snapshot() != null && black.snapshot() != null
                            && white.snapshot().ply() == 0
                            && !white.snapshot().gameId().equals(firstGame)
                            && white.snapshot().gameId().equals(black.snapshot().gameId())
                            && "Bob".equals(white.snapshot().whiteName()));
            System.out.println("Rematch gameId: " + white.snapshot().gameId()
                    + ", White=" + white.snapshot().whiteName()
                    + ", Black=" + white.snapshot().blackName());

            System.out.println("Loopback demo complete.");
        }
    }

    private static boolean gameOver(GameSnapshot snapshot) {
        return snapshot != null && snapshot.gameOver();
    }

    private static void move(MatchSession session, String uci, int expectedPly) throws Exception {
        session.move(uci).get(5, TimeUnit.SECONDS);
        await("move " + uci, 5_000,
                () -> session.snapshot() != null && session.snapshot().ply() == expectedPly);
    }

    private static void await(String what, long timeoutMillis, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        throw new IllegalStateException("timed out waiting for " + what);
    }
}
