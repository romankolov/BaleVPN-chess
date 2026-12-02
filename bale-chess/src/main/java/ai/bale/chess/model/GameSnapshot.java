package ai.bale.chess.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Immutable authoritative position. A snapshot is the unit of reconciliation:
 *  applying one replaces the receiver's state atomically; snapshots are never
 *  merged with locally inferred positions. */
public final class GameSnapshot {
    private final String gameId;
    private final String fen;
    private final int ply;
    private final String lastMoveUci;
    private final PlayerColor turn;
    private final boolean inCheck;
    private final boolean gameOver;
    private final Winner winner;
    private final ResultReason reason;
    private final List<String> moveHistoryUci;
    private final String stateHash;
    private final String chatCursor;
    private final PlayerColor hostColor;
    private final String whiteName;
    private final String blackName;

    public GameSnapshot(String gameId, String fen, int ply, String lastMoveUci,
                        PlayerColor turn, boolean inCheck, boolean gameOver,
                        Winner winner, ResultReason reason,
                        List<String> moveHistoryUci, String stateHash,
                        String chatCursor, PlayerColor hostColor,
                        String whiteName, String blackName) {
        this.gameId = Objects.requireNonNull(gameId, "gameId");
        this.fen = Objects.requireNonNull(fen, "fen");
        this.ply = ply;
        this.lastMoveUci = lastMoveUci;
        this.turn = Objects.requireNonNull(turn, "turn");
        this.inCheck = inCheck;
        this.gameOver = gameOver;
        this.winner = winner == null ? Winner.NONE : winner;
        this.reason = reason;
        this.moveHistoryUci = Collections.unmodifiableList(
                new ArrayList<>(moveHistoryUci == null ? java.util.Collections.<String>emptyList() : moveHistoryUci));
        this.stateHash = Objects.requireNonNull(stateHash, "stateHash");
        this.chatCursor = chatCursor == null ? "" : chatCursor;
        this.hostColor = Objects.requireNonNull(hostColor, "hostColor");
        this.whiteName = whiteName == null ? "" : whiteName;
        this.blackName = blackName == null ? "" : blackName;
    }

    public String gameId() { return gameId; }
    public String fen() { return fen; }
    public int ply() { return ply; }
    public String lastMoveUci() { return lastMoveUci; }
    public PlayerColor turn() { return turn; }
    public boolean inCheck() { return inCheck; }
    public boolean gameOver() { return gameOver; }
    public Winner winner() { return winner; }
    public ResultReason reason() { return reason; }
    public List<String> moveHistoryUci() { return moveHistoryUci; }
    public String stateHash() { return stateHash; }
    public String chatCursor() { return chatCursor; }
    public PlayerColor hostColor() { return hostColor; }
    public String whiteName() { return whiteName; }
    public String blackName() { return blackName; }

    public String playerName(PlayerColor colour) {
        return colour == PlayerColor.WHITE ? whiteName : blackName;
    }

    @Override public String toString() {
        return "GameSnapshot{" + gameId + ", ply=" + ply + ", fen='" + fen + "', over=" + gameOver + "}";
    }
}
