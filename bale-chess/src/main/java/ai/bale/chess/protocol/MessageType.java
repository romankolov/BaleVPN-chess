package ai.bale.chess.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Wire message types. See {@code docs/bale-chess-protocol.md}.
 *
 *  <p>Receivers ignore message types they do not know (forward
 *  compatibility: a new optional message must not kill a session). Unknown
 *  envelope versions are rejected by {@link ProtocolCodec}.</p> */
public final class MessageType {
    public static final String HELLO = "hello";
    public static final String WELCOME = "welcome";
    public static final String MOVE = "move";
    public static final String STATE = "state";
    public static final String REJECT = "reject";
    public static final String RESIGN = "resign";
    public static final String DRAW_OFFER = "draw_offer";
    public static final String DRAW_RESPONSE = "draw_response";
    public static final String REMATCH_OFFER = "rematch_offer";
    public static final String REMATCH_RESPONSE = "rematch_response";
    public static final String CHAT = "chat";
    public static final String PING = "ping";
    public static final String PONG = "pong";
    public static final String ERROR = "error";
    public static final String BYE = "bye";
    /** Joiner asks the host for an authoritative snapshot. */
    public static final String SYNC_REQUEST = "sync_request";

    private static final Set<String> KNOWN = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(HELLO, WELCOME, MOVE, STATE, REJECT, RESIGN,
                    DRAW_OFFER, DRAW_RESPONSE, REMATCH_OFFER, REMATCH_RESPONSE, CHAT,
                    PING, PONG, ERROR, BYE, SYNC_REQUEST)));

    private MessageType() {}

    public static boolean isKnown(String type) {
        return type != null && KNOWN.contains(type);
    }

    public static Set<String> known() {
        return KNOWN;
    }
}
