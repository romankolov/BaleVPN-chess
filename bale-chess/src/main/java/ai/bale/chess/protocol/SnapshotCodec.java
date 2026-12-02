package ai.bale.chess.protocol;

import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.model.Winner;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

/** Explicit, strict JSON mapping for {@link GameSnapshot}. Explicit mapping is
 *  used instead of reflection so a hostile peer cannot populate fields with
 *  unexpected types and so the wire names are frozen by tests. */
public final class SnapshotCodec {
    public static final String FEN = "fen";
    public static final String PLY = "ply";
    public static final String LAST_MOVE = "lastMoveUci";
    public static final String TURN = "turn";
    public static final String IN_CHECK = "inCheck";
    public static final String GAME_OVER = "gameOver";
    public static final String WINNER = "winner";
    public static final String REASON = "reason";
    public static final String HISTORY = "moveHistoryUci";
    public static final String STATE_HASH = "stateHash";
    public static final String CHAT_CURSOR = "chatCursor";
    public static final String HOST_COLOR = "hostColor";
    public static final String WHITE_NAME = "whiteName";
    public static final String BLACK_NAME = "blackName";
    /** Included in the standalone snapshot payload so a decoded state can be
     *  bound to its game; `state` messages strip it because the envelope
     *  carries the same authority. */
    public static final String GAME_ID = "gameId";

    private SnapshotCodec() {}

    public static JsonObject encode(GameSnapshot snapshot) {
        JsonObject out = new JsonObject();
        out.addProperty(GAME_ID, snapshot.gameId());
        out.addProperty(FEN, snapshot.fen());
        out.addProperty(PLY, snapshot.ply());
        if (snapshot.lastMoveUci() != null) out.addProperty(LAST_MOVE, snapshot.lastMoveUci());
        out.addProperty(TURN, snapshot.turn().name());
        out.addProperty(IN_CHECK, snapshot.inCheck());
        out.addProperty(GAME_OVER, snapshot.gameOver());
        out.addProperty(WINNER, snapshot.winner().name());
        if (snapshot.reason() != null) out.addProperty(REASON, snapshot.reason().name());
        JsonArray history = new JsonArray();
        for (String uci : snapshot.moveHistoryUci()) history.add(uci);
        out.add(HISTORY, history);
        out.addProperty(STATE_HASH, snapshot.stateHash());
        out.addProperty(CHAT_CURSOR, snapshot.chatCursor() == null ? "" : snapshot.chatCursor());
        out.addProperty(HOST_COLOR, snapshot.hostColor().name());
        out.addProperty(WHITE_NAME, snapshot.whiteName());
        out.addProperty(BLACK_NAME, snapshot.blackName());
        return out;
    }

    /** Snapshot payload for a `state` message.
     *
     *  The envelope already carries the game id, and {@link ProtocolCodec}
     *  refuses payloads that redefine envelope fields, so this variant drops
     *  the redundant key. */
    public static JsonObject encodeForEnvelope(GameSnapshot snapshot) {
        JsonObject out = encode(snapshot);
        out.remove(GAME_ID);
        return out;
    }

    /** Decode an authoritative snapshot. The envelope supplies the game id;
     *  a payload that carries a different one is a protocol violation. */
    public static GameSnapshot decode(String gameId, JsonObject payload) throws ProtocolException {
        if (gameId == null || gameId.isEmpty()) throw new ProtocolException("state without gameId");
        if (payload == null) throw new ProtocolException("state without payload");
        if (payload.has("gameId")) {
            String claimed = requireString(payload, "gameId");
            if (!gameId.equals(claimed)) throw new ProtocolException("gameId mismatch in state");
        }
        String fen = requireString(payload, FEN);
        int ply = requireInt(payload, PLY);
        if (ply < 0 || ply > 2048) throw new ProtocolException("ply out of range");
        String lastMove = optionalString(payload, LAST_MOVE);
        PlayerColor turn = parseColor(requireString(payload, TURN));
        boolean inCheck = requireBoolean(payload, IN_CHECK);
        boolean gameOver = requireBoolean(payload, GAME_OVER);
        Winner winner = parseWinner(requireString(payload, WINNER));
        ResultReason reason = gameOver || payload.has(REASON) && !payload.get(REASON).isJsonNull()
                ? parseReason(optionalString(payload, REASON)) : null;
        List<String> history = requireStringArray(payload, HISTORY);
        if (history.size() != ply) throw new ProtocolException("history length does not match ply");
        String stateHash = requireString(payload, STATE_HASH);
        String chatCursor = payload.has(CHAT_CURSOR) ? requireString(payload, CHAT_CURSOR) : "";
        PlayerColor hostColor = parseColor(requireString(payload, HOST_COLOR));
        String whiteName = requireString(payload, WHITE_NAME);
        String blackName = requireString(payload, BLACK_NAME);
        return new GameSnapshot(gameId, fen, ply, lastMove, turn, inCheck, gameOver, winner,
                reason, history, stateHash, chatCursor, hostColor, whiteName, blackName);
    }

    public static String requireString(JsonObject object, String name) throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new ProtocolException(name + " must be a string");
        }
        return value.getAsString();
    }

    public static String optionalString(JsonObject object, String name) throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new ProtocolException(name + " must be a string");
        }
        return value.getAsString();
    }

    public static int requireInt(JsonObject object, String name) throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new ProtocolException(name + " must be a number");
        }
        try {
            return new java.math.BigDecimal(value.getAsString()).intValueExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new ProtocolException(name + " must be an integer");
        }
    }

    public static long requireLong(JsonObject object, String name) throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new ProtocolException(name + " must be a number");
        }
        try {
            return new java.math.BigDecimal(value.getAsString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new ProtocolException(name + " must be an integer");
        }
    }

    public static boolean requireBoolean(JsonObject object, String name) throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new ProtocolException(name + " must be a boolean");
        }
        return value.getAsBoolean();
    }

    public static List<String> requireStringArray(JsonObject object, String name)
            throws ProtocolException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonArray()) throw new ProtocolException(name + " must be an array");
        List<String> out = new ArrayList<>();
        for (JsonElement element : value.getAsJsonArray()) {
            if (element == null || !element.isJsonPrimitive()
                    || !element.getAsJsonPrimitive().isString()) {
                throw new ProtocolException(name + " must contain only strings");
            }
            out.add(element.getAsString());
        }
        return out;
    }

    public static JsonArray strings(List<String> values) {
        JsonArray array = new JsonArray();
        if (values != null) for (String value : values) array.add(new JsonPrimitive(value));
        return array;
    }

    private static PlayerColor parseColor(String value) throws ProtocolException {
        try {
            return PlayerColor.fromWire(value);
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("unknown colour: " + value);
        }
    }

    private static Winner parseWinner(String value) throws ProtocolException {
        try {
            return Winner.valueOf(value);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ProtocolException("unknown winner: " + value);
        }
    }

    private static ResultReason parseReason(String value) throws ProtocolException {
        if (value == null) throw new ProtocolException("game over without reason");
        try {
            return ResultReason.valueOf(value);
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("unknown result reason: " + value);
        }
    }
}
