package ai.bale.chess.android.ui;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.chess.ChessGame;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;
import ai.bale.chess.session.MatchSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-Java board/chat/rematch presenter.
 *
 * <p>Owns the touch-move state machine: square selection, legal-target
 * computation (delegated to {@link ChessGame}, i.e. chesslib), and the explicit
 * promotion picker. It never mutates the authoritative game; every move is
 * forwarded to the host through {@link Actions}. This class has no Android
 * imports, so it is exercised on the JVM by {@code GamePresenterTest}.
 */
public final class GamePresenter {

    /** Sink for player intents. Implemented by the activity over the core. */
    public interface Actions {
        void move(String uci);
        void resign();
        void offerDraw();
        void respondDraw(boolean accept);
        void offerRematch();
        void respondRematch(boolean accept);
        void sendChat(String text);
        void requestSnapshot();
        void leave();
    }

    /** Rendering surface. The activity implements it with material views. */
    public interface View {
        void renderBoard(String fen, PlayerColor orientation, String lastMoveUci,
                         String selectedSquare, Set<String> legalTargets);

        void renderStatus(String turnLine, String connectionLine, String banner);

        void renderMoves(List<String> sanTokens);

        void renderChat(List<ChatMessage> messages);

        void renderPromotionChoices(List<String> uciMoves);

        void renderGameOver(String banner, boolean rematchOfferedByPeer, boolean rematchOfferedByMe);

        void showError(String message);

        void scrollChatToEnd();
    }

    public static final int MAX_CHAT_CODE_POINTS = 500;
    private static final String[] PROMOTION_SUFFIXES = {"q", "r", "b", "n"};

    private final Actions actions;
    private final View view;
    private final PlayerColor playerColor;
    private final String opponentName;
    private final List<ChatMessage> chat = new ArrayList<>();

    private GameSnapshot snapshot;
    private MatchSession.State connection = MatchSession.State.CONNECTING;
    private String selectedSquare = "";
    private List<String> pendingPromotion = Collections.emptyList();
    private boolean drawOfferedByPeer;
    private boolean drawOfferedByMe;
    private boolean rematchOfferedByPeer;
    private boolean rematchOfferedByMe;
    private String lastError = "";

    public GamePresenter(Actions actions, View view, PlayerColor playerColor, String opponentName) {
        if (actions == null) throw new IllegalArgumentException("actions required");
        if (view == null) throw new IllegalArgumentException("view required");
        this.actions = actions;
        this.view = view;
        this.playerColor = playerColor == null ? PlayerColor.WHITE : playerColor;
        this.opponentName = opponentName == null || opponentName.isEmpty() ? "Opponent" : opponentName;
        setChat(this.chat);
    }

    // ─── inbound events ─────────────────────────────────────────

    public void onSnapshot(GameSnapshot next) {
        if (next == null) return;
        snapshot = next;
        if (isGameOver()) {
            selectedSquare = "";
            pendingPromotion = Collections.emptyList();
        } else if (!selectedSquare.isEmpty() && legalMovesFrom(selectedSquare).isEmpty()) {
            selectedSquare = "";
        }
        lastError = "";
        render();
        view.renderMoves(sanTokens());
    }

    public void onReject(String code, String message) {
        lastError = describeReject(code, message);
        selectedSquare = "";
        pendingPromotion = Collections.emptyList();
        view.showError(lastError);
        render();
    }

    public void onError(String code, String message) {
        lastError = message == null || message.isEmpty() ? code : message;
        view.showError(lastError);
    }

    public void onConnection(MatchSession.State state) {
        if (state == null) return;
        connection = state;
        render();
    }

    public void onDrawOffer() {
        drawOfferedByPeer = true;
        render();
    }

    public void onDrawResponse(boolean accepted, String reason) {
        drawOfferedByMe = false;
        if (!accepted) {
            view.showError("Draw offer declined" + (reason == null || reason.isEmpty() ? "" : " (" + reason + ")"));
        }
        render();
    }

    public void onRematchOffer() {
        rematchOfferedByPeer = true;
        render();
    }

    public void onRematchResponse(boolean accepted) {
        rematchOfferedByMe = false;
        if (!accepted) view.showError("Rematch declined");
        render();
    }

    public void onChat(ChatMessage message) {
        if (message == null) return;
        for (ChatMessage existing : chat) {
            if (existing.msgId() != null && existing.msgId().equals(message.msgId())) return;
        }
        chat.add(message);
        view.renderChat(Collections.unmodifiableList(new ArrayList<>(chat)));
        view.scrollChatToEnd();
    }

    /** Replaces the chat view with the core's history (call on match start). */
    public void setChat(List<ChatMessage> history) {
        chat.clear();
        if (history != null) chat.addAll(history);
        view.renderChat(Collections.unmodifiableList(new ArrayList<>(chat)));
        view.scrollChatToEnd();
    }

    // ─── player intents ─────────────────────────────────────────

    /** Board tap. Selects a piece, moves, or opens the promotion picker. */
    public void tap(String square) {
        if (square == null || square.isEmpty()) return;
        if (!pendingPromotion.isEmpty()) return; // the picker owns input
        if (!canAct()) {
            view.showError(actBlockReason());
            return;
        }
        List<String> legal = legalMoves();
        if (!selectedSquare.isEmpty()) {
            String from = selectedSquare;
            List<String> matches = new ArrayList<>();
            for (String uci : legal) {
                if (uci.startsWith(from) && uci.substring(2, 4).equals(square)) matches.add(uci);
            }
            if (matches.size() == 1) {
                selectedSquare = "";
                pendingPromotion = Collections.emptyList();
                actions.move(matches.get(0));
                render();
                return;
            }
            if (matches.size() > 1) {
                pendingPromotion = matches;
                view.renderPromotionChoices(new ArrayList<>(matches));
                return;
            }
            if (hasMoveFrom(legal, square)) {
                selectedSquare = square;
                render();
                return;
            }
            selectedSquare = "";
            render();
            return;
        }
        if (hasMoveFrom(legal, square)) {
            selectedSquare = square;
            render();
        }
    }

    /** Completes a promotion; {@code uci} must be one of the offered moves. */
    public void choosePromotion(String uci) {
        if (uci == null || pendingPromotion.isEmpty()) return;
        if (!pendingPromotion.contains(uci)) {
            view.showError("Choose a promotion piece");
            return;
        }
        pendingPromotion = Collections.emptyList();
        selectedSquare = "";
        actions.move(uci);
        render();
    }

    public void cancelPromotion() {
        pendingPromotion = Collections.emptyList();
        render();
    }

    public void confirmDraw(boolean accept) {
        drawOfferedByPeer = false;
        actions.respondDraw(accept);
        render();
    }

    public void confirmRematch(boolean accept) {
        rematchOfferedByPeer = false;
        actions.respondRematch(accept);
        render();
    }

    public void resign() {
        // Resigning is allowed on either side's turn, but not before the first
        // position arrives and not after the game ended.
        if (snapshot == null) {
            view.showError("You can resign once the game has started");
            return;
        }
        if (isGameOver()) return;
        actions.resign();
    }

    public void offerDraw() {
        if (!canAct() || isGameOver()) {
            view.showError("A draw can only be offered during a live game");
            return;
        }
        drawOfferedByMe = true;
        actions.offerDraw();
        render();
    }

    public void offerRematch() {
        if (rematchOfferedByMe) return;
        rematchOfferedByMe = true;
        actions.offerRematch();
        render();
    }

    public void requestSnapshot() {
        actions.requestSnapshot();
    }

    public void leave() {
        actions.leave();
    }

    public void sendChat(String raw) {
        if (raw == null) return;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return;
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_CHAT_CODE_POINTS) {
            view.showError("Message is limited to " + MAX_CHAT_CODE_POINTS + " characters");
            return;
        }
        actions.sendChat(trimmed);
    }

    // ─── state for the view/tests ───────────────────────────────

    public GameSnapshot snapshot() { return snapshot; }
    public PlayerColor playerColor() { return playerColor; }
    public String opponentName() { return opponentName; }
    public String selectedSquare() { return selectedSquare; }
    public List<String> pendingPromotion() { return Collections.unmodifiableList(pendingPromotion); }
    public List<ChatMessage> chat() { return Collections.unmodifiableList(chat); }
    public String lastError() { return lastError; }
    public MatchSession.State connection() { return connection; }
    public boolean drawOfferedByPeer() { return drawOfferedByPeer; }
    public boolean drawOfferedByMe() { return drawOfferedByMe; }
    public boolean rematchOfferedByPeer() { return rematchOfferedByPeer; }
    public boolean rematchOfferedByMe() { return rematchOfferedByMe; }
    public boolean isGameOver() { return snapshot != null && snapshot.gameOver(); }
    public boolean isMyTurn() {
        return snapshot != null && !snapshot.gameOver() && snapshot.turn() == playerColor;
    }

    public boolean canAct() {
        return snapshot != null && !snapshot.gameOver()
                && connection != MatchSession.State.ENDED
                && connection != MatchSession.State.RECONNECTING
                && isMyTurn();
    }

    public String orientationLabel() {
        return playerColor == PlayerColor.WHITE ? "White" : "Black";
    }

    /** Target squares of the selected piece; empty when nothing is selected. */
    public Set<String> legalTargets() {
        Set<String> targets = new LinkedHashSet<>();
        if (selectedSquare.isEmpty() || snapshot == null) return targets;
        for (String uci : legalMovesFrom(selectedSquare)) targets.add(uci.substring(2, 4));
        return targets;
    }

    public List<String> sanTokens() {
        if (snapshot == null) return Collections.emptyList();
        String san;
        try {
            san = new ChessGame(snapshot.fen()).sanWithMoveNumbers();
        } catch (RuntimeException invalid) {
            return Collections.singletonList("(position unavailable)");
        }
        if (san == null || san.trim().isEmpty()) return Collections.emptyList();
        List<String> tokens = new ArrayList<>();
        for (String token : san.trim().split("\\s+")) {
            if (!token.isEmpty()) tokens.add(token);
        }
        return tokens;
    }

    public String turnLine() {
        if (snapshot == null) return "Waiting for the first position…";
        if (snapshot.gameOver()) return resultLine();
        if (connection == MatchSession.State.RECONNECTING) return "Reconnecting…";
        if (isMyTurn()) {
            return snapshot.inCheck() ? "Your move — you are in check" : "Your move (" + orientationLabel() + ")";
        }
        return "Waiting for " + opponentName + " (" + orientationLabel() + " to move next)";
    }

    public String connectionLine() {
        switch (connection) {
            case CONNECTING: return "Connecting…";
            case IN_GAME: return "Connected";
            case RECONNECTING: return "Reconnecting…";
            case ENDED: return "Disconnected";
            default: return "…";
        }
    }

    public String banner() {
        StringBuilder out = new StringBuilder(turnLine());
        if (drawOfferedByPeer) out.append(" • draw offered");
        if (drawOfferedByMe) out.append(" • draw pending");
        if (rematchOfferedByPeer) out.append(" • rematch offered");
        if (rematchOfferedByMe) out.append(" • rematch pending");
        return out.toString();
    }

    public String resultLine() {
        if (snapshot == null) return "";
        Winner winner = snapshot.winner();
        String reason = reasonLabel(snapshot.reason());
        if (winner == Winner.NONE || winner == Winner.DRAW) {
            return "Draw" + (reason.isEmpty() ? "" : " — " + reason);
        }
        boolean youWin = winner == Winner.WHITE && playerColor == PlayerColor.WHITE
                || winner == Winner.BLACK && playerColor == PlayerColor.BLACK;
        String side = winner == Winner.WHITE ? "White" : "Black";
        return (youWin ? "You win" : opponentName + " wins")
                + " — " + side + (reason.isEmpty() ? "" : " by " + reason);
    }

    public boolean canRematch() { return isGameOver() || rematchOfferedByPeer; }

    public boolean canResign() { return !isGameOver() && snapshot != null; }

    public boolean canOfferDraw() { return canAct(); }

    // ─── internals ──────────────────────────────────────────────

    private void render() {
        view.renderBoard(snapshot == null ? null : snapshot.fen(), playerColor,
                snapshot == null ? null : snapshot.lastMoveUci(), selectedSquare, legalTargets());
        view.renderStatus(turnLine(), connectionLine(), banner());
        if (isGameOver()) {
            view.renderGameOver(resultLine(), rematchOfferedByPeer, rematchOfferedByMe);
        }
    }

    private boolean hasMoveFrom(List<String> legal, String square) {
        for (String uci : legal) if (uci.startsWith(square)) return true;
        return false;
    }

    private List<String> legalMovesFrom(String square) {
        List<String> out = new ArrayList<>();
        for (String uci : legalMoves()) {
            if (uci.startsWith(square)) out.add(uci);
        }
        return out;
    }

    private List<String> legalMoves() {
        if (snapshot == null) return Collections.emptyList();
        try {
            return new ChessGame(snapshot.fen()).legalMovesUci();
        } catch (RuntimeException invalid) {
            return Collections.emptyList();
        }
    }

    private String actBlockReason() {
        if (snapshot == null) return "Waiting for the position";
        if (snapshot.gameOver()) return "The game is over";
        if (connection == MatchSession.State.RECONNECTING) return "Reconnecting — moves are paused";
        if (!isMyTurn()) return "It is not your move";
        return "You cannot move right now";
    }

    private static String describeReject(String code, String message) {
        String base;
        if ("ILLEGAL_MOVE".equals(code)) base = "Illegal move";
        else if ("OUT_OF_ORDER".equals(code)) base = "Move out of order";
        else if ("NOT_YOUR_TURN".equals(code) || "UNAUTHORIZED".equals(code)) base = "Not your move";
        else if ("GAME_OVER".equals(code)) base = "The game is already over";
        else base = code == null ? "Move rejected" : "Move rejected (" + code + ")";
        return message == null || message.isEmpty() ? base : base + ": " + message;
    }

    private static String reasonLabel(ResultReason reason) {
        if (reason == null) return "";
        switch (reason) {
            case CHECKMATE: return "checkmate";
            case STALEMATE: return "stalemate";
            case RESIGNATION: return "resignation";
            case FIFTY_MOVE_RULE: return "fifty-move rule";
            case THREEFOLD_REPETITION: return "threefold repetition";
            case INSUFFICIENT_MATERIAL: return "insufficient material";
            case DRAW_AGREEMENT: return "agreement";
            case ABANDONED: return "abandoned";
            default: return reason.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        }
    }

    /** Promotion suffixes offered by the picker, in display order. */
    public static String[] promotionSuffixes() { return PROMOTION_SUFFIXES.clone(); }
}
