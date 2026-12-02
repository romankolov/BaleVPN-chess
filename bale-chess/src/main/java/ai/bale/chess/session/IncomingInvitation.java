package ai.bale.chess.session;

import ai.bale.chess.contacts.Contact;

/** An incoming Bale call that the core has classified as a playable chess
 *  invitation. The UI renders Accept/Decline from this object only. */
public final class IncomingInvitation {
    private final String peerId;
    private final String displayName;
    private final Contact contact;

    public IncomingInvitation(String peerId, String displayName, Contact contact) {
        if (peerId == null || peerId.isEmpty()) throw new IllegalArgumentException("peer id required");
        this.peerId = peerId;
        this.displayName = displayName == null ? "" : displayName;
        this.contact = contact;
    }

    public String peerId() { return peerId; }
    public String displayName() { return displayName; }
    public Contact contact() { return contact; }
}
