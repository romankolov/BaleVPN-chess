package ai.bale.chess.model;

/** Game winner. {@code NONE} is used only while the game is still running. */
public enum Winner {
    WHITE,
    BLACK,
    DRAW,
    NONE;

    public static Winner of(PlayerColor colour) {
        return colour == PlayerColor.WHITE ? WHITE : BLACK;
    }

    public static Winner fromWire(String value) {
        if (value == null) return NONE;
        try {
            return valueOf(value);
        } catch (IllegalArgumentException ex) {
            return NONE;
        }
    }
}
