package ai.bale.chess.model;

import com.github.bhlangonijr.chesslib.Side;

/** The two chess colours. Kept independent of chesslib so the protocol and UI
 *  never need to depend on a rules-engine enum. */
public enum PlayerColor {
    WHITE,
    BLACK;

    public PlayerColor opposite() {
        return this == WHITE ? BLACK : WHITE;
    }

    public Side toSide() {
        return this == WHITE ? Side.WHITE : Side.BLACK;
    }

    public static PlayerColor fromSide(Side side) {
        return side == Side.WHITE ? WHITE : BLACK;
    }

    public static PlayerColor fromWire(String value) {
        if ("WHITE".equals(value)) return WHITE;
        if ("BLACK".equals(value)) return BLACK;
        throw new IllegalArgumentException("unknown colour: " + value);
    }
}
