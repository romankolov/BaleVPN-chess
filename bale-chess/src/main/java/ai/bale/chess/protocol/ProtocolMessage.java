package ai.bale.chess.protocol;

import com.google.gson.JsonObject;

import java.util.Objects;

/** One decoded protocol envelope. Payload fields live at the top level in the
 *  JSON representation, matching docs/bale-chess-protocol.md. */
public final class ProtocolMessage {
    private final int version;
    private final String type;
    private final String gameId;
    private final long seq;
    private final JsonObject payload;

    public ProtocolMessage(int version, String type, String gameId, long seq, JsonObject payload) {
        this.version = version;
        this.type = Objects.requireNonNull(type, "type");
        this.gameId = gameId;
        this.seq = seq;
        this.payload = payload == null ? new JsonObject() : payload;
    }

    public int version() { return version; }
    public String type() { return type; }
    public String gameId() { return gameId; }
    public long seq() { return seq; }
    public JsonObject payload() { return payload; }

    public String string(String name) {
        return payload.has(name) && !payload.get(name).isJsonNull()
                ? payload.get(name).getAsString() : null;
    }

    public long longValue(String name, long defaultValue) {
        return payload.has(name) && !payload.get(name).isJsonNull()
                ? payload.get(name).getAsLong() : defaultValue;
    }

    public boolean bool(String name, boolean defaultValue) {
        return payload.has(name) && !payload.get(name).isJsonNull()
                ? payload.get(name).getAsBoolean() : defaultValue;
    }
}
