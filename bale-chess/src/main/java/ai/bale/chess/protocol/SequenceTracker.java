package ai.bale.chess.protocol;

/** Tracks one sender's session sequence. A gap is not committed: the caller
 * must request a host snapshot and explicitly reset after reconciliation. */
public final class SequenceTracker {
    private long last;

    public synchronized Outcome inspect(long sequence) {
        if (sequence < 1) throw new IllegalArgumentException("sequence must be positive");
        if (sequence <= last) return Outcome.DUPLICATE;
        if (last == Long.MAX_VALUE || sequence != last + 1) return Outcome.GAP;
        last = sequence;
        return Outcome.NEXT;
    }

    /** Only a verified authoritative resync should advance past a gap. */
    public synchronized void resetAfterSnapshot(long sequence) {
        if (sequence < last) throw new IllegalArgumentException("cannot move sequence backwards");
        last = sequence;
    }

    public synchronized long last() { return last; }
    public enum Outcome { NEXT, DUPLICATE, GAP }
}
