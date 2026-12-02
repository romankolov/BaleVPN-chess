package ai.bale.chess.protocol;

/** Machine-readable reason codes used by {@code reject}, {@code error} and
 *  session-ending callbacks. Codes are part of the wire contract. */
public final class Codes {
    // ── reject codes (host → joiner) ─────────────────────────────────
    public static final String ILLEGAL_MOVE = "ILLEGAL_MOVE";
    public static final String OUT_OF_ORDER = "OUT_OF_ORDER";
    public static final String GAME_OVER = "GAME_OVER";
    public static final String BAD_PROMOTION = "BAD_PROMOTION";
    public static final String HASH_MISMATCH = "HASH_MISMATCH";
    public static final String UNAUTHORIZED = "UNAUTHORIZED";

    // ── generic errors ───────────────────────────────────────────────
    public static final String PROTOCOL_ERROR = "PROTOCOL_ERROR";
    public static final String UNSUPPORTED_VERSION = "UNSUPPORTED_VERSION";
    public static final String OVERSIZED_FRAME = "OVERSIZED_FRAME";
    public static final String TRANSPORT = "TRANSPORT";
    public static final String CHAT_RATE_LIMITED = "RATE_LIMITED";
    public static final String CHAT_INVALID = "EMPTY_OR_OVERSIZE";
    public static final String NOT_IN_GAME = "NOT_IN_GAME";
    public static final String NOT_YOUR_TURN = "NOT_YOUR_TURN";
    public static final String UNKNOWN_TYPE = "UNKNOWN_TYPE";

    // ── session end reasons ─────────────────────────────────────────
    public static final String END_CANCELLED = "CANCELLED";
    public static final String END_DECLINED = "DECLINED";
    public static final String END_TIMEOUT = "TIMEOUT";
    public static final String END_REJECTED = "REJECTED";
    public static final String END_NO_PEER = "NO_PEER";
    public static final String END_NOT_AUTHENTICATED = "NOT_AUTHENTICATED";
    public static final String END_CHANNEL_ENDED = "CHANNEL_ENDED";
    public static final String END_PEER_LEFT = "PEER_LEFT";
    public static final String END_CLOSED = "CLOSED";
    public static final String END_CALL_ACTIVE = "CALL_ACTIVE";
    public static final String END_RATE_LIMITED = "RATE_LIMITED";

    // ── incoming admission reasons ──────────────────────────────────
    public static final String NOT_A_PLAYER = "NOT_A_PLAYER";
    public static final String UNKNOWN_CALLER = "UNKNOWN_CALLER";
    public static final String CALLABILITY_UNKNOWN = "CALLABILITY_UNKNOWN";
    public static final String BUSY = "BUSY";

    private Codes() {}
}
