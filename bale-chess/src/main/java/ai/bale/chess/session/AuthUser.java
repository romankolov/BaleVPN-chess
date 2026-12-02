package ai.bale.chess.session;

import java.util.Objects;

public final class AuthUser {
    private final String peerId;
    private final String displayName;

    public AuthUser(String peerId, String displayName) {
        this.peerId = Objects.requireNonNull(peerId, "peerId");
        this.displayName = displayName == null ? "" : displayName;
    }

    public String peerId() { return peerId; }
    public String displayName() { return displayName; }
}
