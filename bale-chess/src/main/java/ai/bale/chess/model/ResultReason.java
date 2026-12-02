package ai.bale.chess.model;

/** Why a game ended. These values are part of the wire protocol. */
public enum ResultReason {
    CHECKMATE,
    RESIGNATION,
    STALEMATE,
    THREEFOLD_REPETITION,
    FIFTY_MOVE_RULE,
    INSUFFICIENT_MATERIAL,
    DRAW_AGREEMENT,
    ABANDONED
}
