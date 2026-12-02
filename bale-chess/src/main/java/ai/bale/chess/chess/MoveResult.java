package ai.bale.chess.chess;

import ai.bale.chess.model.GameSnapshot;

/** Result of an authoritative move attempt. Rejected attempts never mutate
 *  {@link GameServer}'s committed position. */
public final class MoveResult {
    private final boolean accepted;
    private final String code;
    private final String message;
    private final GameSnapshot snapshot;

    private MoveResult(boolean accepted, String code, String message, GameSnapshot snapshot) {
        this.accepted = accepted;
        this.code = code;
        this.message = message;
        this.snapshot = snapshot;
    }

    public static MoveResult accepted(GameSnapshot snapshot) {
        return new MoveResult(true, null, null, snapshot);
    }

    public static MoveResult rejected(String code, String message, GameSnapshot snapshot) {
        return new MoveResult(false, code, message, snapshot);
    }

    public boolean accepted() { return accepted; }
    public String code() { return code; }
    public String message() { return message; }
    public GameSnapshot snapshot() { return snapshot; }
}
