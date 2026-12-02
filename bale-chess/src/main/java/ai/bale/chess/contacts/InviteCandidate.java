package ai.bale.chess.contacts;

import java.util.Objects;

/** The only contact type the UI is allowed to render an Invite button for. */
public final class InviteCandidate {
    private final String peerId;
    private final String displayName;

    public InviteCandidate(String peerId, String displayName) {
        this.peerId = Objects.requireNonNull(peerId, "peerId");
        this.displayName = displayName == null ? "" : displayName;
    }

    public String peerId() { return peerId; }
    public String displayName() { return displayName; }

    @Override public boolean equals(Object other) {
        if (!(other instanceof InviteCandidate)) return false;
        InviteCandidate that = (InviteCandidate) other;
        return peerId.equals(that.peerId);
    }

    @Override public int hashCode() { return peerId.hashCode(); }

    @Override public String toString() {
        return "InviteCandidate{" + peerId + ", '" + displayName + "'}";
    }
}
