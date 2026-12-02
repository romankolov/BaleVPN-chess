package ai.bale.chess.protocol;

/** Checked protocol decode/validation failure. */
public class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;

    public ProtocolException(String message) {
        super(message);
    }
}
