package ai.bale.chess.contacts;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Core-owned contacts/eligibility. Groups, channels, bots and UNKNOWN entities
 *  can be displayed as non-invitable rows, but are never returned as
 *  {@link InviteCandidate}s. The authenticated user is excluded entirely. */
public final class ContactsService {
    private final ContactSource source;
    private final String selfPeerId;
    private final int pageSize;
    private final Listener listener;

    private final LinkedHashMap<String, Contact> byPeerId = new LinkedHashMap<>();
    private String cursor;
    private boolean exhausted;
    private String lastCursorRequested;

    public ContactsService(ContactSource source, String selfPeerId, int pageSize, Listener listener) {
        this.source = Objects.requireNonNull(source, "source");
        this.selfPeerId = selfPeerId == null ? "" : selfPeerId;
        this.pageSize = pageSize <= 0 ? 50 : pageSize;
        this.listener = listener == null ? new Listener() {} : listener;
    }

    public synchronized boolean refresh() {
        try {
            ContactSource.Page page = source.fetch(null, pageSize);
            byPeerId.clear();
            cursor = null;
            exhausted = false;
            lastCursorRequested = null;
            merge(page);
            publish();
            return true;
        } catch (Exception ex) {
            listener.onError("CONTACTS_UNAVAILABLE", "could not load contacts");
            return false;
        }
    }

    public synchronized boolean loadMore() {
        if (exhausted) return false;
        String requestCursor = cursor;
        if (requestCursor != null && requestCursor.equals(lastCursorRequested)) {
            // A misbehaving source returned the same cursor twice; stop rather
            // than spin forever.
            exhausted = true;
            return false;
        }
        try {
            ContactSource.Page page = source.fetch(requestCursor, pageSize);
            lastCursorRequested = requestCursor;
            merge(page);
            publish();
            return true;
        } catch (Exception ex) {
            listener.onError("CONTACTS_UNAVAILABLE", "could not load more contacts");
            return false;
        }
    }

    /** Callable, USER-only rows. Safe to render with an Invite button. */
    public synchronized List<InviteCandidate> list(String query) {
        String q = normalize(query);
        List<InviteCandidate> out = new ArrayList<>();
        for (Contact contact : byPeerId.values()) {
            if (!contact.isInvitable()) continue;
            if (!matches(contact, q)) continue;
            out.add(new InviteCandidate(contact.peerId(), contact.displayName()));
        }
        out.sort(Comparator.comparing(InviteCandidate::displayName,
                String.CASE_INSENSITIVE_ORDER).thenComparing(InviteCandidate::peerId));
        return Collections.unmodifiableList(out);
    }

    /** Every known row (including greyed non-invitable entries). */
    public synchronized List<Contact> allContacts(String query) {
        String q = normalize(query);
        List<Contact> out = new ArrayList<>();
        for (Contact contact : byPeerId.values()) {
            if (matches(contact, q)) out.add(contact);
        }
        out.sort(Comparator.comparing(Contact::displayName,
                String.CASE_INSENSITIVE_ORDER).thenComparing(Contact::peerId));
        return Collections.unmodifiableList(out);
    }

    public synchronized String cursor() { return cursor; }
    public synchronized boolean isExhausted() { return exhausted; }

    private void merge(ContactSource.Page page) {
        if (page == null) {
            exhausted = true;
            return;
        }
        for (ContactSource.RawContact raw : page.contacts()) {
            Contact classified = classify(raw);
            if (classified == null) continue; // self or malformed
            Contact existing = byPeerId.get(classified.peerId());
            byPeerId.put(classified.peerId(), existing == null
                    ? classified : mergeDuplicate(existing, classified));
        }
        String next = page.nextCursor();
        if (next == null || next.isEmpty() || next.equals(cursor)) {
            exhausted = true;
            cursor = null;
        } else {
            cursor = next;
        }
    }

    private Contact classify(ContactSource.RawContact raw) {
        if (raw == null || raw.peerId() == null) return null;
        String peerId = raw.peerId().trim();
        if (peerId.isEmpty() || peerId.equals(selfPeerId)) return null;
        EntityKind kind = raw.kindHint();
        if (kind == EntityKind.GROUP) {
            return new Contact(peerId, raw.displayName(), kind, Callability.NOT_CALLABLE,
                    "GROUP_NOT_PLAYER");
        }
        if (kind == EntityKind.CHANNEL) {
            return new Contact(peerId, raw.displayName(), kind, Callability.NOT_CALLABLE,
                    "CHANNEL_NOT_PLAYER");
        }
        if (kind == EntityKind.BOT) {
            return new Contact(peerId, raw.displayName(), kind, Callability.NOT_CALLABLE,
                    "BOT_NOT_SUPPORTED");
        }
        if (kind == EntityKind.UNKNOWN) {
            return new Contact(peerId, raw.displayName(), EntityKind.UNKNOWN,
                    Callability.UNKNOWN, nonEmpty(raw.reasonCode(), "UNKNOWN_ENTITY"));
        }
        // USER: only a decoded/stable native user identity can be invited.
        if (!raw.stableIdentity()) {
            return new Contact(peerId, raw.displayName(), EntityKind.USER,
                    Callability.UNKNOWN, "MISSING_STABLE_IDENTITY");
        }
        if (raw.callabilityHint() == Callability.NOT_CALLABLE) {
            return new Contact(peerId, raw.displayName(), EntityKind.USER,
                    Callability.NOT_CALLABLE, nonEmpty(raw.reasonCode(), "NOT_CALLABLE"));
        }
        if (raw.callabilityHint() == null || raw.callabilityHint() == Callability.UNKNOWN) {
            return new Contact(peerId, raw.displayName(), EntityKind.USER,
                    Callability.UNKNOWN, nonEmpty(raw.reasonCode(), "CALLABILITY_UNKNOWN"));
        }
        return new Contact(peerId, raw.displayName(), EntityKind.USER,
                Callability.CALLABLE, "PRIVATE_USER");
    }

    /** Conflicting duplicate metadata is resolved conservatively: a non-user
     *  record wins over a user record so a group id can never become invitable
     *  merely because another page repeated it as a user. */
    private Contact mergeDuplicate(Contact a, Contact b) {
        if (a.kind() != EntityKind.USER || b.kind() != EntityKind.USER) {
            Contact nonUser = a.kind() != EntityKind.USER ? a : b;
            if (nonUser.kind() == EntityKind.USER) {
                // both non-user kinds differ; keep the first but mark it
                // non-callable, which is already the case.
                return a;
            }
            return nonUser;
        }
        if (a.isInvitable() != b.isInvitable()) return a.isInvitable() ? b : a;
        return b;
    }

    private static boolean matches(Contact contact, String q) {
        if (q.isEmpty()) return true;
        return contact.displayName().toLowerCase(Locale.ROOT).contains(q)
                || contact.peerId().toLowerCase(Locale.ROOT).contains(q);
    }

    private static String normalize(String query) {
        return query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private void publish() {
        listener.onContactsChanged(list(""), allContacts(""));
    }

    public interface Listener {
        default void onContactsChanged(List<InviteCandidate> inviteCandidates,
                                       List<Contact> allContacts) {}
        default void onError(String code, String message) {}
    }
}
