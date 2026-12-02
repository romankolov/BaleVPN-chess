package ai.bale.chess.chat;

/** Immutable chat line. Text is sanitized plain text, never HTML/BBCode. */
public final class ChatMessage {
    private final String msgId;
    private final String senderPeerId;
    private final String text;
    private final long seq;
    private final long timestampMillis;
    private final boolean outgoing;

    public ChatMessage(String msgId, String senderPeerId, String text, long seq,
                       long timestampMillis, boolean outgoing) {
        this.msgId = msgId;
        this.senderPeerId = senderPeerId;
        this.text = text;
        this.seq = seq;
        this.timestampMillis = timestampMillis;
        this.outgoing = outgoing;
    }

    public String msgId() { return msgId; }
    public String senderPeerId() { return senderPeerId; }
    public String text() { return text; }
    public long seq() { return seq; }
    public long timestampMillis() { return timestampMillis; }
    public boolean outgoing() { return outgoing; }
}
