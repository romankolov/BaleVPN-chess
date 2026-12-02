package ai.bale.chess;

import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import static org.junit.Assert.*;

/** Core-owned contact classification, pagination and eligibility. */
public class ContactsTest {

    /** Scripted native pages, including malformed and duplicate records. */
    private static final class Scripted implements ContactSource {
        final Deque<Page> pages = new ArrayDeque<>();
        final List<String> cursors = new ArrayList<>();
        int failures;
        boolean failNext;

        @Override public Page fetch(String cursor, int limit) throws Exception {
            cursors.add(cursor);
            if (failNext) {
                failNext = false;
                failures++;
                throw new IllegalStateException("native failure");
            }
            return pages.isEmpty() ? new Page(List.of(), null) : pages.removeFirst();
        }
    }

    private static ContactSource.RawContact user(String id, String name, Callability callable,
                                                String reason) {
        return new ContactSource.RawContact(id, name, EntityKind.USER, true, callable, reason);
    }

    @Test public void mixedPagesNeverExposeGroupsChannelsBotsOrUnknowns() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(Arrays.asList(
                user("self", "Me", Callability.CALLABLE, null),
                user("u1", "Alice", Callability.CALLABLE, null),
                new ContactSource.RawContact("g1", "Family", EntityKind.GROUP, true,
                        Callability.CALLABLE, null),
                new ContactSource.RawContact("c1", "News", EntityKind.CHANNEL, true,
                        Callability.CALLABLE, null),
                new ContactSource.RawContact("b1", "Bot", EntityKind.BOT, true,
                        Callability.CALLABLE, null),
                new ContactSource.RawContact(null, "No id", EntityKind.USER, true, null, null),
                new ContactSource.RawContact("  ", "Blank id", EntityKind.USER, true, null, null)),
                "page2"));
        source.pages.add(new ContactSource.Page(Arrays.asList(
                user("u1", "Alice duplicate", Callability.NOT_CALLABLE, "BLOCKED"),
                new ContactSource.RawContact("u2", "Bob", EntityKind.USER, false,
                        Callability.CALLABLE, null),
                new ContactSource.RawContact("u3", "Carol", EntityKind.USER, true,
                        Callability.UNKNOWN, "CALLABILITY_UNKNOWN"),
                new ContactSource.RawContact("x1", "Mystery", EntityKind.UNKNOWN, false,
                        Callability.UNKNOWN, null)),
                null));

        ContactsService contacts = new ContactsService(source, "self", 10, null);
        assertTrue(contacts.refresh());
        assertEquals(1, source.cursors.size());
        assertNull(source.cursors.get(0));
        assertEquals(1, contacts.list("").size());
        assertEquals("u1", contacts.list("").get(0).peerId());
        assertEquals("Alice", contacts.list("").get(0).displayName());

        assertTrue(contacts.loadMore());
        assertTrue(contacts.isExhausted());
        assertFalse(contacts.loadMore());
        assertTrue(contacts.list("").isEmpty());

        List<Contact> all = contacts.allContacts("");
        assertEquals(7, all.size());
        assertNull(find(all, "self"));
        assertEquals(EntityKind.GROUP, find(all, "g1").kind());
        assertEquals(Callability.NOT_CALLABLE, find(all, "g1").callability());
        assertEquals("GROUP_NOT_PLAYER", find(all, "g1").reasonCode());
        assertEquals("CHANNEL_NOT_PLAYER", find(all, "c1").reasonCode());
        assertEquals("BOT_NOT_SUPPORTED", find(all, "b1").reasonCode());
        assertEquals("BLOCKED", find(all, "u1").reasonCode());
        assertEquals(Callability.NOT_CALLABLE, find(all, "u1").callability());
        assertEquals("MISSING_STABLE_IDENTITY", find(all, "u2").reasonCode());
        assertEquals(Callability.UNKNOWN, find(all, "u2").callability());
        assertEquals("CALLABILITY_UNKNOWN", find(all, "u3").reasonCode());
        assertEquals("UNKNOWN_ENTITY", find(all, "x1").reasonCode());
        assertEquals(EntityKind.UNKNOWN, find(all, "x1").kind());
    }

    private static Contact find(List<Contact> contacts, String peerId) {
        for (Contact contact : contacts) if (contact.peerId().equals(peerId)) return contact;
        return null;
    }

    @Test public void nonUserRecordWinsDuplicateMerge() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(List.of(
                user("peer", "Alice", Callability.CALLABLE, null)), "next"));
        source.pages.add(new ContactSource.Page(List.of(
                new ContactSource.RawContact("peer", "Alice", EntityKind.GROUP, true,
                        Callability.CALLABLE, null)), null));
        ContactsService contacts = new ContactsService(source, "self", 10, null);
        assertTrue(contacts.refresh());
        assertTrue(contacts.loadMore());
        assertTrue(contacts.list("").isEmpty());
        assertEquals(EntityKind.GROUP, contacts.allContacts("Alice").get(0).kind());
    }

    @Test public void searchFiltersByNameAndPeerIdOnly() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(List.of(
                user("1001", "Alice", Callability.CALLABLE, null),
                user("1002", "Bob", Callability.CALLABLE, null)), null));
        ContactsService contacts = new ContactsService(source, "self", 10, null);
        assertTrue(contacts.refresh());
        assertEquals(1, contacts.list("ali").size());
        assertEquals(1, contacts.list("1002").size());
        assertTrue(contacts.list("   ").size() == 2);
        assertTrue(contacts.list("1003").isEmpty());
    }

    @Test public void repeatedCursorStopsInsteadOfSpinning() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(List.of(
                user("u1", "Alice", Callability.CALLABLE, null)), "same"));
        source.pages.add(new ContactSource.Page(List.of(
                user("u2", "Bob", Callability.CALLABLE, null)), "same"));
        ContactsService contacts = new ContactsService(source, "self", 10, null);
        assertTrue(contacts.refresh());
        assertTrue(contacts.loadMore());
        assertTrue(contacts.isExhausted());
        assertFalse(contacts.loadMore());
    }

    @Test public void refreshReplacesStateAndSourceFailuresAreReported() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(List.of(
                user("u1", "Alice", Callability.CALLABLE, null)), null));
        List<String> errors = new ArrayList<>();
        ContactsService contacts = new ContactsService(source, "self", 10,
                new ContactsService.Listener() {
                    @Override public void onError(String code, String message) {
                        errors.add(code);
                    }
                });
        assertTrue(contacts.refresh());
        assertEquals(1, contacts.list("").size());
        source.failNext = true;
        assertFalse(contacts.refresh());
        assertEquals(1, errors.size());
        assertEquals("CONTACTS_UNAVAILABLE", errors.get(0));
        // A failed refresh keeps the previous, already-validated list.
        assertEquals(1, contacts.list("").size());
    }

    @Test public void inviteCandidatesAreUniqueSortedAndCarryNoExtraAuthority() {
        Scripted source = new Scripted();
        source.pages.add(new ContactSource.Page(Arrays.asList(
                user("u2", "bob", Callability.CALLABLE, null),
                user("u1", "Alice", Callability.CALLABLE, null),
                user("u2", "bob", Callability.CALLABLE, null)), null));
        ContactsService contacts = new ContactsService(source, "self", 10, null);
        assertTrue(contacts.refresh());
        List<InviteCandidate> candidates = contacts.list("");
        assertEquals(2, candidates.size());
        assertEquals("Alice", candidates.get(0).displayName());
        assertEquals("bob", candidates.get(1).displayName());
        assertEquals(candidates.get(0), new InviteCandidate("u1", "another name"));
    }
}
