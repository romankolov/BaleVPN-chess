package ai.bale.chess.android.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.chess.GameServer;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.session.MatchSession;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** JVM tests for the touch-move / promotion / status presenter. */
public final class GamePresenterTest {

    private static final class Actions implements GamePresenter.Actions {
        final List<String> moves = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        String lastChat;

        @Override public void move(String uci) { moves.add(uci); calls.add("move:" + uci); }
        @Override public void resign() { calls.add("resign"); }
        @Override public void offerDraw() { calls.add("offerDraw"); }
        @Override public void respondDraw(boolean accept) { calls.add("respondDraw:" + accept); }
        @Override public void offerRematch() { calls.add("offerRematch"); }
        @Override public void respondRematch(boolean accept) { calls.add("respondRematch:" + accept); }
        @Override public void sendChat(String text) { lastChat = text; calls.add("chat:" + text); }
        @Override public void requestSnapshot() { calls.add("sync"); }
        @Override public void leave() { calls.add("leave"); }
    }

    private static final class View implements GamePresenter.View {
        String fen;
        PlayerColor orientation;
        String lastMove;
        String selected;
        Set<String> targets;
        String status;
        String connection;
        String banner;
        List<String> san = Collections.emptyList();
        List<String> promotions = Collections.emptyList();
        String gameOver;
        String error;
        List<ChatMessage> chat = Collections.emptyList();
        int chatScrolls;

        @Override public void renderBoard(String fen, PlayerColor orientation, String lastMoveUci,
                                          String selectedSquare, Set<String> legalTargets) {
            this.fen = fen;
            this.orientation = orientation;
            this.lastMove = lastMoveUci;
            this.selected = selectedSquare;
            this.targets = legalTargets;
        }

        @Override public void renderStatus(String turnLine, String connectionLine, String banner) {
            this.status = turnLine;
            this.connection = connectionLine;
            this.banner = banner;
        }

        @Override public void renderMoves(List<String> sanTokens) { this.san = sanTokens; }

        @Override public void renderChat(List<ChatMessage> messages) { this.chat = messages; }

        @Override public void renderPromotionChoices(List<String> uciMoves) {
            this.promotions = uciMoves;
        }

        @Override public void renderGameOver(String banner, boolean peerOffered, boolean meOffered) {
            this.gameOver = banner;
        }

        @Override public void showError(String message) { this.error = message; }

        @Override public void scrollChatToEnd() { chatScrolls++; }
    }

    private Actions actions;
    private View view;

    private GamePresenter presenter(PlayerColor color) {
        actions = new Actions();
        view = new View();
        return new GamePresenter(actions, view, color, "Opponent");
    }

    @Test
    public void selectsPieceAndSendsLegalMove() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g", PlayerColor.WHITE, "me", "them");
        game.onSnapshot(server.snapshot());

        assertTrue(view.status.contains("Your move"));
        assertEquals("White", game.orientationLabel());

        game.tap("e2");
        assertEquals("e2", game.selectedSquare());
        assertTrue(view.targets.contains("e4"));
        assertTrue(view.targets.contains("e3"));

        game.tap("e4");
        assertEquals(Collections.singletonList("e2e4"), actions.moves);
        assertEquals("", game.selectedSquare());

        // The host is authoritative: the local board does not advance until a
        // snapshot arrives.
        assertTrue(view.fen.startsWith("rnbqkbnr"));
        assertTrue(server.applyMove(PlayerColor.WHITE, 1, "e2e4", null, null).accepted());
        game.onSnapshot(server.snapshot());
        assertEquals("e2e4", view.lastMove);
        assertTrue(view.status.contains("Waiting for Opponent"));
    }

    @Test
    public void ignoresTapsWhenNotYourTurnOrReconnecting() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g", PlayerColor.WHITE, "me", "them");
        server.applyMove(PlayerColor.WHITE, 1, "e2e4", null, null);
        game.onSnapshot(server.snapshot());

        game.tap("e7");
        assertTrue(view.error.contains("not your move"));
        assertTrue(actions.moves.isEmpty());

        view.error = null;
        game.onConnection(MatchSession.State.RECONNECTING);
        game.tap("e7");
        assertTrue(view.error.contains("Reconnecting"));
        assertTrue(actions.moves.isEmpty());
        assertFalse(game.canAct());
        assertEquals("Reconnecting…", view.connection);
    }

    @Test
    public void illegalTargetClearsSelectionAndOwnPieceReselects() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g", PlayerColor.WHITE, "me", "them");
        game.onSnapshot(server.snapshot());

        game.tap("e2");
        game.tap("e5"); // empty square, no legal move there
        assertEquals("", game.selectedSquare());
        assertTrue(actions.moves.isEmpty());

        game.tap("e2");
        game.tap("d2"); // another own piece with legal moves
        assertEquals("d2", game.selectedSquare());
        assertTrue(view.targets.contains("d4"));
    }

    @Test
    public void promotionRequiresExplicitChoice() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g2", PlayerColor.BLACK, "them", "me",
                "4k3/1P6/8/8/8/8/8/4K3 w - - 0 1", Collections.emptyList());
        game.onSnapshot(server.snapshot());

        game.tap("b7");
        assertTrue(view.targets.contains("b8"));
        game.tap("b8");

        assertEquals(4, view.promotions.size());
        assertEquals(4, game.pendingPromotion().size());
        assertTrue(actions.moves.isEmpty());

        // Board input is owned by the picker until it resolves.
        game.tap("e1");
        assertEquals(4, game.pendingPromotion().size());

        game.choosePromotion("b7b8n");
        assertEquals(Collections.singletonList("b7b8n"), actions.moves);
        assertTrue(game.pendingPromotion().isEmpty());
    }

    @Test
    public void checkmateBannerAndRematchFlow() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g3", PlayerColor.WHITE, "me", "them");
        assertTrue(server.applyMove(PlayerColor.WHITE, 1, "f2f3", null, null).accepted());
        assertTrue(server.applyMove(PlayerColor.BLACK, 2, "e7e5", null, null).accepted());
        assertTrue(server.applyMove(PlayerColor.WHITE, 3, "g2g4", null, null).accepted());
        assertTrue(server.applyMove(PlayerColor.BLACK, 4, "d8h4", null, null).accepted());

        game.onSnapshot(server.snapshot());
        assertTrue(game.isGameOver());
        assertTrue(view.gameOver.contains("wins"));
        assertTrue(view.gameOver.contains("checkmate"));
        assertTrue(game.canRematch());
        assertFalse(game.canAct());

        game.offerRematch();
        assertTrue(actions.calls.contains("offerRematch"));
        assertTrue(game.rematchOfferedByMe());

        game.onRematchResponse(false);
        assertFalse(game.rematchOfferedByMe());
        assertTrue(view.error.contains("Rematch declined"));
    }

    @Test
    public void drawOfferAndChatRules() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g4", PlayerColor.WHITE, "me", "them");
        game.onSnapshot(server.snapshot());

        game.onDrawOffer();
        assertTrue(game.drawOfferedByPeer());
        assertTrue(game.banner().contains("draw offered"));
        game.confirmDraw(true);
        assertTrue(actions.calls.contains("respondDraw:true"));
        assertFalse(game.drawOfferedByPeer());

        game.offerDraw();
        assertTrue(actions.calls.contains("offerDraw"));
        assertTrue(game.drawOfferedByMe());
        game.onDrawResponse(false, "declined");
        assertFalse(game.drawOfferedByMe());

        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < GamePresenter.MAX_CHAT_CODE_POINTS + 1; i++) longText.append('x');
        view.error = null;
        game.sendChat(longText.toString());
        assertTrue(view.error.contains("limited"));
        assertNull(actions.lastChat);

        game.sendChat("  hello  ");
        assertEquals("hello", actions.lastChat);

        ChatMessage message = new ChatMessage("m1", "them", "hi", 1, 0L, false);
        game.onChat(message);
        game.onChat(message); // duplicate delivery is ignored
        assertEquals(1, view.chat.size());
        // The constructor renders the (empty) history once; the delivered
        // message scrolls again.
        assertTrue(view.chatScrolls >= 2);
    }

    @Test
    public void resignWorksOnTheOpponentsTurn() {
        GamePresenter game = presenter(PlayerColor.WHITE);
        GameServer server = new GameServer("g6", PlayerColor.WHITE, "me", "them");
        assertTrue(server.applyMove(PlayerColor.WHITE, 1, "e2e4", null, null).accepted());
        game.onSnapshot(server.snapshot());
        assertFalse(game.isMyTurn());

        game.resign();
        assertTrue(actions.calls.contains("resign"));
    }

    @Test
    public void rejectSurfacesCodeAndKeepsPosition() {
        GamePresenter game = presenter(PlayerColor.BLACK);
        GameServer server = new GameServer("g5", PlayerColor.WHITE, "them", "me");
        game.onSnapshot(server.snapshot());
        assertEquals("Black", game.orientationLabel());

        game.onReject("ILLEGAL_MOVE", "no such move");
        assertTrue(view.error.contains("Illegal move"));
        assertTrue(view.error.contains("no such move"));
        assertTrue(view.fen.startsWith("rnbqkbnr"));
        assertTrue(game.sanTokens().isEmpty());
    }
}
