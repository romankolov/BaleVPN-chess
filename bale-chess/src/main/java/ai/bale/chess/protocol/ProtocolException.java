package ai.bale.chess.protocol;

/** Checked protocol decode/validation failure. */
public class ProtocolException extends Exception {
    public ProtocolException(String message) {
        super(message);
    }
}
