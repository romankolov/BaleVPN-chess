package ai.bale.chess.contacts;

import java.util.List;

/** Narrow port implemented by the app's JNI contact adapter. It exposes only
 *  metadata the native/wire layer actually knows. Missing metadata must be
 *  represented by UNKNOWN, never guessed. */
public interface ContactSource {
    Page fetch(String cursor, int limit) throws Exception;

    final class Page {
        private final List<RawContact> contacts;
        private final String nextCursor;

        public Page(List<RawContact> contacts, String nextCursor) {
            this.contacts = contacts == null ? List.of() : contacts;
            this.nextCursor = nextCursor;
        }

        public List<RawContact> contacts() { return contacts; }
        public String nextCursor() { return nextCursor; }
    }

    /** Raw native contact. kindHint is UNKNOWN when the wire has no type;
     *  stableIdentity is true only when the native layer supplied a durable
     *  user identity (e.g. a decoded user record, not a bare unresolved ref). */
    final class RawContact {
        private final String peerId;
        private final String displayName;
        private final EntityKind kindHint;
        private final boolean stableIdentity;
        private final Callability callabilityHint;
        private final String reasonCode;

        public RawContact(String peerId, String displayName, EntityKind kindHint,
                          boolean stableIdentity, Callability callabilityHint,
                          String reasonCode) {
            this.peerId = peerId;
            this.displayName = displayName;
            this.kindHint = kindHint == null ? EntityKind.UNKNOWN : kindHint;
            this.stableIdentity = stableIdentity;
            this.callabilityHint = callabilityHint;
            this.reasonCode = reasonCode;
        }

        public static RawContact user(String peerId, String displayName, boolean stableIdentity) {
            return new RawContact(peerId, displayName, EntityKind.USER, stableIdentity,
                    null, null);
        }

        public static RawContact unknown(String peerId, String displayName, String reason) {
            return new RawContact(peerId, displayName, EntityKind.UNKNOWN, false,
                    Callability.UNKNOWN, reason);
        }

        public String peerId() { return peerId; }
        public String displayName() { return displayName; }
        public EntityKind kindHint() { return kindHint; }
        public boolean stableIdentity() { return stableIdentity; }
        public Callability callabilityHint() { return callabilityHint; }
        public String reasonCode() { return reasonCode; }
    }
}
