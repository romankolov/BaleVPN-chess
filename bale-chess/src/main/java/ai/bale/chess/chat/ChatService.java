package ai.bale.chess.chat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Bounded in-session text chat. Message content is never written to logs.
 *
 *  Policy: trim, strip ISO control characters, then require 1..500 Unicode code
 *  points. Oversized/empty messages are surfaced as a soft error to the local
 *  UI and are not transmitted. Outgoing rate limit is a 5-token burst with one
 *  token refilled per second; over-rate messages are also a soft error and are
 *  dropped. Inbound messages are deduplicated by msgId and session seq. */
public final class ChatService {
    public static final int MAX_CODE_POINTS = 500;
    public static final int MAX_HISTORY = 200;
    private static final int SEEN_IDS = 400;

    private final String localPeerId;
    private final Listener listener;
    private final LongSupplier clockMillis;
    private final ArrayDeque<ChatMessage> history = new ArrayDeque<>();
    private final Set<String> seenMsgIds = new LinkedHashSet<>();
    private long lastInboundSeq = 0;
    private long lastSeq = 0;
    private double tokens = 5.0;
    private long lastRefillNanos;

    public ChatService(String localPeerId, Listener listener) {
        this(localPeerId, listener, System::currentTimeMillis);
    }

    public ChatService(String localPeerId, Listener listener, LongSupplier clockMillis) {
        this.localPeerId = localPeerId == null ? "" : localPeerId;
        this.listener = listener == null ? new Listener() {} : listener;
        this.clockMillis = clockMillis;
        this.lastRefillNanos = System.nanoTime();
    }

    /** Sanitize and validate without sending. Returns null if invalid. */
    public static String sanitize(String raw) {
        if (raw == null) return null;
        StringBuilder out = new StringBuilder(raw.length());
        raw.codePoints().forEach(cp -> {
            if (!Character.isISOControl(cp)) out.appendCodePoint(cp);
        });
        String text = out.toString().trim();
        if (text.isEmpty()) return null;
        if (text.codePointCount(0, text.length()) > MAX_CODE_POINTS) return null;
        return text;
    }

    public synchronized SendResult send(String rawText, OutgoingSender sender) {
        String text = sanitize(rawText);
        if (text == null) {
            listener.onSoftError("EMPTY_OR_OVERSIZE", "message must be 1-500 characters");
            return SendResult.DROPPED_INVALID;
        }
        refill();
        if (tokens < 1.0) {
            listener.onSoftError("RATE_LIMITED", "chat rate limit reached");
            return SendResult.DROPPED_RATE_LIMIT;
        }
        tokens -= 1.0;
        String msgId = UUID.randomUUID().toString();
        try {
            long seq = sender.send(msgId, text);
            lastSeq = Math.max(lastSeq, seq);
            ChatMessage message = new ChatMessage(msgId, localPeerId, text, seq,
                    clockMillis.getAsLong(), true);
            append(message);
            listener.onMessage(message);
            return SendResult.SENT;
        } catch (Exception ex) {
            listener.onSoftError("SEND_FAILED", "chat message was not sent");
            return SendResult.DROPPED_TRANSPORT;
        }
    }

    public synchronized boolean receive(String msgId, String senderPeerId, String rawText,
                                        long seq, long timestampMillis) {
        if (msgId == null || msgId.isEmpty() || seenMsgIds.contains(msgId)) return false;
        if (seq <= lastInboundSeq) return false;
        String text = sanitize(rawText);
        if (text == null) return false;
        lastInboundSeq = seq;
        lastSeq = Math.max(lastSeq, seq);
        remember(msgId);
        ChatMessage message = new ChatMessage(msgId, senderPeerId, text, seq,
                timestampMillis <= 0 ? clockMillis.getAsLong() : timestampMillis, false);
        append(message);
        listener.onMessage(message);
        return true;
    }

    /** Highest session sequence assigned to a chat message seen so far. Used
     *  as the advisory chat cursor in authoritative snapshots. */
    public synchronized long lastSeq() {
        return lastSeq;
    }

    public synchronized List<ChatMessage> history() {
        return Collections.unmodifiableList(new ArrayList<>(history));
    }

    private void append(ChatMessage message) {
        history.addLast(message);
        while (history.size() > MAX_HISTORY) history.removeFirst();
    }

    private void remember(String msgId) {
        seenMsgIds.add(msgId);
        while (seenMsgIds.size() > SEEN_IDS) {
            String first = seenMsgIds.iterator().next();
            seenMsgIds.remove(first);
        }
    }

    private void refill() {
        long now = System.nanoTime();
        double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
        if (elapsedSeconds > 0) {
            tokens = Math.min(5.0, tokens + elapsedSeconds);
            lastRefillNanos = now;
        }
    }

    public enum SendResult {
        SENT,
        DROPPED_INVALID,
        DROPPED_RATE_LIMIT,
        DROPPED_TRANSPORT
    }

    public interface OutgoingSender {
        /** Assign the session sequence and transmit; return the assigned seq. */
        long send(String msgId, String text) throws Exception;
    }

    public interface Listener {
        default void onMessage(ChatMessage message) {}
        default void onSoftError(String code, String message) {}
    }
}
