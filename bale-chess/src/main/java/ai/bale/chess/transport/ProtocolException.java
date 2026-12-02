package ai.bale.chess.transport;

/** Wire framing/protocol violation. The session treats this as terminal for
 *  the current channel; callers must not continue parsing a failed stream. */
public final class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;

    public ProtocolException(String message) {
        super(message);
    }
}
