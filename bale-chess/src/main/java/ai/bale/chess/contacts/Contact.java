package ai.bale.chess.contacts;

import java.util.Objects;

/** Core-owned contact classification. The UI must not infer either kind or
 *  callability from a display name. */
public final class Contact {
    private final String peerId;
    private final String displayName;
    private final EntityKind kind;
    private final Callability callability;
    private final String reasonCode;

    public Contact(String peerId, String displayName, EntityKind kind,
                   Callability callability, String reasonCode) {
        this.peerId = Objects.requireNonNull(peerId, "peerId");
        this.displayName = displayName == null ? "" : displayName;
        this.kind = kind == null ? EntityKind.UNKNOWN : kind;
        this.callability = callability == null ? Callability.UNKNOWN : callability;
        this.reasonCode = reasonCode == null ? "" : reasonCode;
    }

    public String peerId() { return peerId; }
    public String displayName() { return displayName; }
    public EntityKind kind() { return kind; }
    public Callability callability() { return callability; }
    public String reasonCode() { return reasonCode; }

    public boolean isInvitable() {
        return kind == EntityKind.USER && callability == Callability.CALLABLE
                && !peerId.trim().isEmpty();
    }

    @Override public String toString() {
        return "Contact{" + peerId + ", " + kind + ", " + callability + ", " + reasonCode + "}";
    }
}
