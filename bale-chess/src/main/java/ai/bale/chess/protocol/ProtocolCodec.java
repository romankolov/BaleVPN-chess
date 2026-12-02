package ai.bale.chess.protocol;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Strict JSON envelope codec. Session sequencing is a separate responsibility. */
public final class ProtocolCodec {
    public static final int VERSION = 1;
    private static final Gson GSON = new Gson();
    private ProtocolCodec() {}

    public static byte[] encode(ProtocolMessage message) {
        JsonObject root = new JsonObject();
        root.addProperty("v", message.version());
        root.addProperty("type", message.type());
        if (message.gameId() != null) root.addProperty("gameId", message.gameId());
        root.addProperty("seq", message.seq());
        for (String key : message.payload().keySet()) {
            if (key.equals("v") || key.equals("type") || key.equals("gameId") || key.equals("seq"))
                throw new IllegalArgumentException("payload redefines envelope: " + key);
            root.add(key, message.payload().get(key));
        }
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static ProtocolMessage decode(byte[] utf8) throws ProtocolException {
        if (utf8 == null || utf8.length == 0) throw new ProtocolException("empty JSON payload");
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8)).toString();
            JsonReader reader = new JsonReader(new StringReader(json));
            reader.setStrictness(Strictness.STRICT);
            JsonElement parsed = GSON.getAdapter(JsonElement.class).read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new ProtocolException("trailing data");
            if (parsed == null || !parsed.isJsonObject()) throw new ProtocolException("message must be object");
            JsonObject root = parsed.getAsJsonObject();
            int version = Math.toIntExact(number(root.get("v"), "v"));
            if (version != VERSION) throw new ProtocolException("unsupported version: " + version);
            String type = string(root.get("type"), "type");
            if (type.isEmpty()) throw new ProtocolException("empty type");
            long seq = number(root.get("seq"), "seq");
            if (seq < 1) throw new ProtocolException("seq must be >= 1");
            String gameId = root.has("gameId") ? string(root.get("gameId"), "gameId") : null;
            JsonObject payload = new JsonObject();
            for (String key : root.keySet()) {
                if (!key.equals("v") && !key.equals("type") && !key.equals("gameId") && !key.equals("seq"))
                    payload.add(key, root.get(key));
            }
            return new ProtocolMessage(version, type, gameId, seq, payload);
        } catch (ProtocolException ex) {
            throw ex;
        } catch (IOException | JsonParseException | IllegalStateException | ArithmeticException ex) {
            throw new ProtocolException("malformed protocol JSON");
        }
    }

    private static long number(JsonElement value, String field) throws ProtocolException {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new ProtocolException(field + " must be an integer");
        try { return new BigDecimal(value.getAsString()).longValueExact(); }
        catch (NumberFormatException | ArithmeticException ex) { throw new ProtocolException(field + " must be an integer"); }
    }

    private static String string(JsonElement value, String field) throws ProtocolException {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new ProtocolException(field + " must be a string");
        return value.getAsString();
    }
}
