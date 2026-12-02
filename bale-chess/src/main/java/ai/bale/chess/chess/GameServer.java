package ai.bale.chess.chess;

import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;

import java.util.List;

/** Transport-agnostic authoritative game. One instance exists per match and
 *  lives on the call acceptor (host). Both local and remote moves pass through
 *  {@link #applyMove}, which commits only after chesslib full validation. */
public final class GameServer {
    private final String gameId;
    private final PlayerColor hostColor;
    private final String hostName;
    private final String joinerName;
    private ChessGame game;
    private Winner forcedWinner;
    private ResultReason forcedReason;
    private String chatCursor = "";

    public GameServer(String gameId, PlayerColor hostColor, String hostName, String joinerName) {
        this.gameId = gameId;
        this.hostColor = hostColor;
        this.hostName = hostName == null ? "" : hostName;
        this.joinerName = joinerName == null ? "" : joinerName;
        this.game = new ChessGame();
    }

    /** Resume an existing authoritative position without reconstructing or
     *  trusting a client-provided move list as rules truth. */
    public GameServer(String gameId, PlayerColor hostColor, String hostName,
                      String joinerName, String fen, List<String> historyUci) {
        this.gameId = gameId;
        this.hostColor = hostColor;
        this.hostName = hostName == null ? "" : hostName;
        this.joinerName = joinerName == null ? "" : joinerName;
        this.game = new ChessGame(fen);
        if (historyUci != null && !historyUci.isEmpty()) {
            // Replaying is verification/orchestration only; chesslib remains
            // the source of legality and draw state. The resulting FEN must
            // match the supplied authoritative FEN.
            ChessGame replay = new ChessGame();
            for (String uci : historyUci) replay.applyUci(uci);
            if (!replay.fen().equals(game.fen())) {
                throw new IllegalArgumentException("FEN does not match move history");
            }
            this.game = replay;
        }
    }

    public String gameId() { return gameId; }
    public PlayerColor hostColor() { return hostColor; }
    public PlayerColor joinerColor() { return hostColor.opposite(); }
    public String hostName() { return hostName; }
    public String joinerName() { return joinerName; }
    /** A defensive copy; callers cannot mutate the committed authoritative state. */
    public synchronized ChessGame game() { return game.copy(); }

    /** Starting FEN of the current game (standard chess for v1). */
    public synchronized String startFen() { return game.startFen(); }

    /** PGN for the current position; call at game end for a finished score. */
    public synchronized String pgn(java.time.LocalDate date) { return Pgn.export(snapshot(), date); }

    public synchronized void chatCursor(String chatCursor) {
        this.chatCursor = chatCursor == null ? "" : chatCursor;
    }

    public synchronized boolean isGameOver() {
        return forcedReason != null || game.status().gameOver();
    }

    public synchronized MoveResult applyMove(PlayerColor actor, int expectedPly, String uci,
                                String claimedFenAfter, String claimedStateHash) {
        GameSnapshot before = snapshot();
        if (isGameOver()) {
            return MoveResult.rejected("GAME_OVER", "the game is over", before);
        }
        if (expectedPly != game.ply() + 1) {
            return MoveResult.rejected("OUT_OF_ORDER", "expected ply " + (game.ply() + 1), before);
        }
        if (actor == null || actor != game.turn()) {
            return MoveResult.rejected("UNAUTHORIZED", "actor is not the player to move", before);
        }
        ChessGame working = game.copy();
        ChessGame.MoveValidation validation = working.validateUci(uci);
        if (!validation.ok()) {
            return MoveResult.rejected(validation.code(), validation.message(), before);
        }
        String resultingFen;
        String resultingHash;
        try {
            working.applyUci(uci);
            resultingFen = working.fen();
            resultingHash = working.stateHash();
        } catch (IllegalArgumentException ex) {
            return MoveResult.rejected("ILLEGAL_MOVE", ex.getMessage(), before);
        }
        if (claimedFenAfter != null && !claimedFenAfter.equals(resultingFen)) {
            return MoveResult.rejected("HASH_MISMATCH", "claimed FEN does not match the move", before);
        }
        if (claimedStateHash != null && !claimedStateHash.equals(resultingHash)) {
            return MoveResult.rejected("HASH_MISMATCH", "claimed state hash does not match", before);
        }
        game = working;
        return MoveResult.accepted(snapshot());
    }

    public synchronized GameSnapshot resign(PlayerColor actor) {
        if (actor == null) throw new IllegalArgumentException("actor required");
        if (!isGameOver()) {
            forcedWinner = Winner.of(actor.opposite());
            forcedReason = ResultReason.RESIGNATION;
        }
        return snapshot();
    }

    public synchronized GameSnapshot agreeDraw() {
        if (!isGameOver()) {
            forcedWinner = Winner.DRAW;
            forcedReason = ResultReason.DRAW_AGREEMENT;
        }
        return snapshot();
    }

    public synchronized GameSnapshot abandon() {
        if (!isGameOver()) {
            forcedWinner = Winner.NONE;
            forcedReason = ResultReason.ABANDONED;
        }
        return snapshot();
    }

    public synchronized GameSnapshot snapshot() {
        PositionStatus status = game.status();
        Winner winner = forcedReason != null ? forcedWinner : status.winner();
        ResultReason reason = forcedReason != null ? forcedReason : status.reason();
        boolean over = forcedReason != null || status.gameOver();
        String whiteName = hostColor == PlayerColor.WHITE ? hostName : joinerName;
        String blackName = hostColor == PlayerColor.BLACK ? hostName : joinerName;
        return new GameSnapshot(gameId, game.fen(), game.ply(), game.lastMoveUci(),
                game.turn(), game.inCheck(), over, winner, reason,
                game.historyUci(), game.stateHash(), chatCursor, hostColor,
                whiteName, blackName);
    }
}
