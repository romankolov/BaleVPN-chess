package ai.bale.chess.chess;

import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;

/** Value returned by the chesslib adapter after every position inspection. */
public final class PositionStatus {
    private final boolean gameOver;
    private final Winner winner;
    private final ResultReason reason;

    private PositionStatus(boolean gameOver, Winner winner, ResultReason reason) {
        this.gameOver = gameOver;
        this.winner = winner;
        this.reason = reason;
    }

    public static PositionStatus ongoing() {
        return new PositionStatus(false, Winner.NONE, null);
    }

    public static PositionStatus gameOver(Winner winner, ResultReason reason) {
        return new PositionStatus(true, winner, reason);
    }

    public boolean gameOver() { return gameOver; }
    public Winner winner() { return winner; }
    public ResultReason reason() { return reason; }
}
