package ai.bale.chess.android.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.session.ChessSession;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** JVM tests for the contacts screen presenter (eligibility rendering). */
public final class ContactsPresenterTest {

    static class Actions implements ContactsPresenter.Actions {
        final List<String> invited = new ArrayList<>();
        final List<String> calls = new ArrayList<>();

        @Override public void refresh(Runnable done) { calls.add("refresh"); done.run(); }
        @Override public void loadMore(Runnable done) { calls.add("loadMore"); done.run(); }
        @Override public void invite(String peerId) { invited.add(peerId); calls.add("invite:" + peerId); }
        @Override public void cancelInvite() { calls.add("cancel"); }
    }

    private static final class View implements ContactsPresenter.View {
        List<ContactsPresenter.Row> rows = Collections.emptyList();
        String status;
        boolean busy;
        boolean canLoadMore;
        boolean inviting;
        String error;

        @Override public void renderRows(List<ContactsPresenter.Row> rows) { this.rows = rows; }

        @Override public void renderStatus(String line, boolean busy, boolean canLoadMore,
                                           boolean inviting) {
            this.status = line;
            this.busy = busy;
            this.canLoadMore = canLoadMore;
            this.inviting = inviting;
        }

        @Override public void showError(String message) { this.error = message; }
    }

    private static ContactSource source(final List<ContactSource.RawContact> contacts) {
        return (cursor, limit) -> new ContactSource.Page(contacts, null);
    }

    private static ContactsService service(List<ContactSource.RawContact> contacts) {
        ContactsService service = new ContactsService(source(contacts), "self", 50,
                new ContactsService.Listener() {});
        assertTrue(service.refresh());
        return service;
    }

    private static ContactsPresenter presenter(ContactsService service) {
        Actions actions = new Actions();
        View view = new View();
        ContactsPresenter presenter = new ContactsPresenter(actions, view);
        presenter.setContacts(service.allContacts(""));
        return presenter;
    }

    @Test
    public void rendersOnlyCallableUsersAsInvitable() {
        ContactsService service = service(Arrays.asList(
                new ContactSource.RawContact("alice", "Alice", EntityKind.USER, true,
                        Callability.CALLABLE, "PRIVATE_USER"),
                new ContactSource.RawContact("group1", "Team", EntityKind.GROUP, false,
                        Callability.NOT_CALLABLE, null),
                new ContactSource.RawContact("ghost", "Ghost", EntityKind.UNKNOWN, false,
                        Callability.UNKNOWN, "UNRESOLVED_PEER"),
                new ContactSource.RawContact("self", "Me", EntityKind.USER, true,
                        Callability.CALLABLE, "PRIVATE_USER")));

        ContactsPresenter presenter = presenter(service);
        List<ContactsPresenter.Row> rows = presenter.rows();
        assertEquals(3, rows.size()); // self is always excluded

        ContactsPresenter.Row alice = row(rows, "alice");
        assertTrue(alice.inviteEnabled);
        assertEquals("Tap to invite", alice.detail);

        ContactsPresenter.Row group = row(rows, "group1");
        assertFalse(group.inviteEnabled);
        assertTrue(group.detail.contains("Group"));

        ContactsPresenter.Row ghost = row(rows, "ghost");
        assertFalse(ghost.inviteEnabled);
        assertTrue(ghost.detail.contains("Not resolvable"));
    }

    @Test
    public void inviteSendsOnlyEligiblePeersAndSupportsCancel() {
        ContactsService service = service(Collections.singletonList(
                new ContactSource.RawContact("alice", "Alice", EntityKind.USER, true,
                        Callability.CALLABLE, "PRIVATE_USER")));
        Actions actions = new Actions();
        View view = new View();
        ContactsPresenter presenter = new ContactsPresenter(actions, view);
        presenter.setContacts(service.allContacts(""));

        presenter.invite(new ContactsPresenter.Row("ghost", "Ghost", "x", false, false));
        assertTrue(actions.invited.isEmpty());

        ContactsPresenter.Row alice = presenter.rows().get(0);
        presenter.onSessionState(ChessSession.State.IDLE, "");
        presenter.invite(alice);
        assertEquals(Collections.singletonList("alice"), actions.invited);
        assertEquals("alice", presenter.invitingPeerId());

        presenter.onSessionState(ChessSession.State.INVITING, "alice");
        ContactsPresenter.Row pending = presenter.rows().get(0);
        assertTrue(pending.invitePending);
        assertTrue(pending.detail.contains("Calling"));
        assertTrue(view.status.contains("Calling"));

        presenter.invite(pending);
        assertTrue(actions.calls.contains("cancel"));

        presenter.onSessionState(ChessSession.State.IDLE, "");
        assertFalse(presenter.rows().get(0).invitePending);
    }

    @Test
    public void searchFiltersByNameAndPeerId() {
        ContactsService service = service(Arrays.asList(
                new ContactSource.RawContact("alice", "Alice", EntityKind.USER, true,
                        Callability.CALLABLE, "PRIVATE_USER"),
                new ContactSource.RawContact("bob99", "Bob", EntityKind.USER, true,
                        Callability.CALLABLE, "PRIVATE_USER")));
        ContactsPresenter presenter = presenter(service);

        presenter.setQuery("ali");
        assertEquals(1, presenter.rows().size());
        assertEquals("alice", presenter.rows().get(0).peerId);

        presenter.setQuery("bob99");
        assertEquals(1, presenter.rows().size());
        assertEquals("bob99", presenter.rows().get(0).peerId);

        presenter.setQuery("nobody");
        assertTrue(presenter.rows().isEmpty());
    }

    @Test
    public void classifyingUnknownMetadataIsNeverInvitable() {
        ContactsService service = service(Collections.singletonList(
                new ContactSource.RawContact("nohash", "No Hash", EntityKind.USER, true,
                        Callability.NOT_CALLABLE, "MISSING_ACCESS_HASH")));
        ContactsPresenter presenter = presenter(service);
        ContactsPresenter.Row row = presenter.rows().get(0);
        assertFalse(row.inviteEnabled);
        assertTrue(row.detail.contains("No private peer identity"));
    }

    @Test
    public void busyStateReflectsIoAndBlocksDuplicateRefreshes() {
        Actions actions = new Actions() {
            @Override public void refresh(Runnable done) { calls.add("refresh"); }
        };
        View view = new View();
        ContactsPresenter presenter = new ContactsPresenter(actions, view);
        presenter.refresh();
        assertTrue(presenter.isBusy());
        assertTrue(view.status.contains("Loading"));
        presenter.refresh();
        assertEquals(Collections.singletonList("refresh"), actions.calls);
    }

    @Test
    public void connectionHintAndErrorsAreVisible() {
        Actions actions = new Actions();
        View view = new View();
        ContactsPresenter presenter = new ContactsPresenter(actions, view);

        presenter.setHint("Connecting to Bale…");
        assertEquals("Connecting to Bale…", view.status);

        presenter.onError("CONTACTS_UNAVAILABLE", null);
        assertTrue(view.status.contains("Contacts unavailable"));
        assertTrue(view.status.contains("pull down to retry"));
        assertEquals("Contacts unavailable", presenter.lastError());

        presenter.clearError();
        presenter.setHint("");
        presenter.setContacts(Collections.<Contact>emptyList());
        assertTrue(view.status.contains("No Bale contacts yet"));
        assertTrue(presenter.hasLoaded());
    }

    @Test
    public void emptyListBeforeTheFirstLoadSaysLoading() {
        ContactsPresenter presenter = new ContactsPresenter(new Actions(), new View());
        assertTrue(presenter.statusLine().contains("Loading"));
        assertFalse(presenter.hasLoaded());
    }

    @Test
    public void unknownContactsAreListedButNeverInvitable() {
        ContactsService service = service(Collections.singletonList(
                new ContactSource.RawContact("mystery", "", EntityKind.UNKNOWN, false,
                        Callability.UNKNOWN, null)));
        ContactsPresenter presenter = presenter(service);
        List<ContactsPresenter.Row> rows = presenter.rows();
        assertEquals(1, rows.size()); // listed, but greyed out
        assertFalse(rows.get(0).inviteEnabled);
        assertTrue(rows.get(0).detail.contains("Unknown entity"));
        assertTrue(service.list("").isEmpty());
    }

    private static ContactsPresenter.Row row(List<ContactsPresenter.Row> rows, String peerId) {
        for (ContactsPresenter.Row row : rows) if (row.peerId.equals(peerId)) return row;
        throw new AssertionError("missing row " + peerId);
    }
}
