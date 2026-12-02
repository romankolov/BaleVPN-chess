package ai.bale.chess.session;

import ai.bale.chess.chess.ChessGame;
import ai.bale.chess.chess.PositionStatus;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;

/** Verify a host snapshot before replacing client state. Chesslib is the
 * source of board-derived results. Agreement and resignation are external
 * outcomes and may only end a position that was still playable. */
public final class SnapshotValidator {
    private SnapshotValidator() {}
    public static void validate(GameSnapshot snapshot, PlayerColor localColor) {
        if (snapshot == null || localColor == null || snapshot.gameId() == null || snapshot.gameId().isEmpty()
                || snapshot.hostColor() != localColor.opposite() || snapshot.moveHistoryUci() == null
                || snapshot.fen() == null || snapshot.stateHash() == null || snapshot.turn() == null
                || snapshot.winner() == null || snapshot.whiteName() == null || snapshot.blackName() == null
                || snapshot.chatCursor() == null)
            throw new IllegalArgumentException("missing snapshot fields");
        if (!snapshot.chatCursor().isEmpty()) {
            if (snapshot.chatCursor().length() > 20) throw new IllegalArgumentException("bad chat cursor");
            for (int i = 0; i < snapshot.chatCursor().length(); i++) {
                if (!Character.isDigit(snapshot.chatCursor().charAt(i))) {
                    throw new IllegalArgumentException("bad chat cursor");
                }
            }
        }
        if ((snapshot.lastMoveUci() == null) != snapshot.moveHistoryUci().isEmpty()) {
            throw new IllegalArgumentException("last move does not match history");
        }
        ChessGame game = new ChessGame();
        for (String move : snapshot.moveHistoryUci()) {
            if (game.status().gameOver()) throw new IllegalArgumentException("moves after automatic result");
            game.applyUci(move);
        }
        if (snapshot.ply() != game.ply() || !game.fen().equals(snapshot.fen())
                || !game.stateHash().equals(snapshot.stateHash()) || game.turn() != snapshot.turn()
                || game.inCheck() != snapshot.inCheck()
                || !java.util.Objects.equals(game.lastMoveUci(), snapshot.lastMoveUci()))
            throw new IllegalArgumentException("inconsistent snapshot position");
        PositionStatus result = game.status();
        if (result.gameOver()) {
            if (!snapshot.gameOver() || snapshot.winner() != result.winner() || snapshot.reason() != result.reason())
                throw new IllegalArgumentException("inconsistent chess result");
        } else if (!snapshot.gameOver()) {
            if (snapshot.winner() != Winner.NONE || snapshot.reason() != null)
                throw new IllegalArgumentException("ongoing game has result");
        } else {
            ResultReason reason = snapshot.reason();
            Winner winner = snapshot.winner();
            if (!((reason == ResultReason.RESIGNATION && (winner == Winner.WHITE || winner == Winner.BLACK))
                    || (reason == ResultReason.DRAW_AGREEMENT && winner == Winner.DRAW)
                    || (reason == ResultReason.ABANDONED && winner == Winner.NONE)))
                throw new IllegalArgumentException("invalid external result");
        }
    }
}
