package ai.bale.chess.android.ui;

import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.session.ChessSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java contacts screen presenter.
 *
 * <p>Rows come from the core's {@code ContactsService}: only rows the core
 * classified as {@code USER + CALLABLE} get an enabled Invite button; every
 * other row is rendered with the core's machine-readable reason. No name-based
 * inference happens here (or anywhere in the app).
 */
public final class ContactsPresenter {

    /** Async contact I/O and call intents, implemented by the activity. */
    public interface Actions {
        /** Runs refresh off the UI thread, then invokes {@code done} on the UI thread. */
        void refresh(Runnable done);
        /** Runs the next page fetch off the UI thread, then invokes {@code done}. */
        void loadMore(Runnable done);
        void invite(String peerId);
        void cancelInvite();
    }

    public interface View {
        void renderRows(List<Row> rows);
        void renderStatus(String line, boolean busy, boolean canLoadMore, boolean inviting);
        void showError(String message);
    }

    /** One rendered contact row. */
    public static final class Row {
        public final String peerId;
        public final String displayName;
        public final String detail;
        public final boolean inviteEnabled;
        public final boolean invitePending;

        Row(String peerId, String displayName, String detail, boolean inviteEnabled, boolean invitePending) {
            this.peerId = peerId;
            this.displayName = displayName;
            this.detail = detail;
            this.inviteEnabled = inviteEnabled;
            this.invitePending = invitePending;
        }
    }

    private final Actions actions;
    private final View view;
    private List<Contact> contacts;
    private String query = "";
    private boolean busy;
    private boolean canLoadMore = true;
    private String invitedPeerId = "";
    private ChessSession.State sessionState = ChessSession.State.IDLE;
    private String lastError = "";
    private String hint = "";
    private boolean loaded;

    public ContactsPresenter(Actions actions, View view) {
        if (actions == null) throw new IllegalArgumentException("actions required");
        if (view == null) throw new IllegalArgumentException("view required");
        this.actions = actions;
        this.view = view;
        this.contacts = new ArrayList<>();
        render();
    }

    /** Connection hint shown instead of the counters while connecting. */
    public void setHint(String hint) {
        this.hint = hint == null ? "" : hint;
        render();
    }

    /** Called with the core's classified rows (never raw wire data). */
    public void setContacts(List<Contact> contacts) {
        this.contacts = contacts == null ? new ArrayList<>() : new ArrayList<>(contacts);
        if (!this.contacts.isEmpty()) lastError = "";
        loaded = true;
        render();
    }

    public void setQuery(String query) {
        this.query = query == null ? "" : query;
        render();
    }

    public void onSessionState(ChessSession.State state, String peerId) {
        this.sessionState = state == null ? ChessSession.State.IDLE : state;
        if (state == ChessSession.State.INVITING) {
            invitedPeerId = peerId == null ? invitedPeerId : peerId;
        } else if (state == ChessSession.State.IDLE || state == ChessSession.State.ENDED) {
            invitedPeerId = "";
        }
        render();
    }

    public void onError(String code, String message) {
        lastError = describe(code, message);
        busy = false;
        view.showError(lastError);
        render();
    }

    /** Clears a stale error, e.g. when a new connection attempt starts. */
    public void clearError() {
        lastError = "";
        render();
    }

    public void refresh() {
        if (busy) return;
        busy = true;
        lastError = "";
        render();
        actions.refresh(() -> {
            busy = false;
            canLoadMore = true;
            render();
        });
    }

    public void loadMore() {
        if (busy || !canLoadMore) return;
        busy = true;
        render();
        actions.loadMore(() -> {
            busy = false;
            render();
        });
    }

    public void exhaust() {
        canLoadMore = false;
        render();
    }

    /** Invites the row's peer, or cancels the pending invitation. */
    public void invite(Row row) {
        if (row == null) return;
        if (row.invitePending) {
            actions.cancelInvite();
            return;
        }
        if (!row.inviteEnabled) return;
        if (sessionState != ChessSession.State.IDLE && sessionState != ChessSession.State.ENDED) {
            view.showError("Finish the current call first");
            return;
        }
        invitedPeerId = row.peerId;
        actions.invite(row.peerId);
        render();
    }

    public List<Row> rows() {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<Row> out = new ArrayList<>();
        for (Contact contact : contacts) {
            if (!matches(contact, needle)) continue;
            boolean invitePending = sessionState == ChessSession.State.INVITING
                    && contact.peerId().equals(invitedPeerId);
            out.add(new Row(contact.peerId(), displayName(contact),
                    detailFor(contact, invitePending), contact.isInvitable(), invitePending));
        }
        return out;
    }

    public boolean isBusy() { return busy; }
    public boolean hasLoaded() { return loaded; }
    public String hint() { return hint; }
    public String query() { return query; }
    public String lastError() { return lastError; }
    public String invitingPeerId() { return invitedPeerId; }

    public String statusLine() {
        if (busy) return "Loading contacts…";
        if (!lastError.isEmpty()) return lastError + " — pull down to retry";
        if (!hint.isEmpty()) return hint;
        if (!loaded) return "Loading contacts…";
        if (loaded && contacts.isEmpty()) {
            return "No Bale contacts yet. Only callable players can be invited — "
                    + "add contacts in the Bale app, then pull down to refresh.";
        }
        int invitable = 0;
        for (Contact contact : contacts) if (contact.isInvitable()) invitable++;
        String base = invitable == 1 ? "1 player available" : invitable + " players available";
        if (sessionState == ChessSession.State.INVITING) return "Calling… (tap the player again to cancel)";
        if (sessionState == ChessSession.State.CONNECTING) return "Connecting the call…";
        if (sessionState == ChessSession.State.RINGING_INCOMING) return "Incoming call";
        return base;
    }

    /** Human label for a core reason code; unknown codes are shown verbatim. */
    public static String reasonLabel(String code) {
        if (code == null || code.isEmpty()) return "Not available";
        switch (code) {
            case "PRIVATE_USER": return "Player";
            case "MISSING_ACCESS_HASH": return "No private peer identity";
            case "UNRESOLVED_PEER": return "Not resolvable";
            case "GROUP_NOT_PLAYER": return "Group — not a player";
            case "CHANNEL_NOT_PLAYER": return "Channel — not a player";
            case "BOT_NOT_SUPPORTED": return "Bot — not supported";
            case "BLOCKED": return "Blocked";
            case "MISSING_STABLE_IDENTITY": return "No stable identity";
            case "CALLABILITY_UNKNOWN": return "Callability unknown";
            case "UNKNOWN_ENTITY": return "Unknown entity";
            case "CONTACTS_UNAVAILABLE": return "Contacts unavailable";
            default: return code;
        }
    }

    private void render() {
        view.renderRows(rows());
        view.renderStatus(statusLine(), busy, canLoadMore, !invitedPeerId.isEmpty());
    }

    private static String describe(String code, String message) {
        if (message != null && !message.isEmpty()) return message;
        if ("CONTACTS_UNAVAILABLE".equals(code)) return "Contacts unavailable";
        return code == null || code.isEmpty() ? "Could not load contacts" : code;
    }

    private static boolean matches(Contact contact, String needle) {
        if (needle.isEmpty()) return true;
        String name = contact.displayName() == null ? "" : contact.displayName().toLowerCase(Locale.ROOT);
        return name.contains(needle) || contact.peerId().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String displayName(Contact contact) {
        String name = contact.displayName();
        if (name != null && !name.trim().isEmpty()) return name;
        return contact.peerId();
    }

    private static String detailFor(Contact contact, boolean invitePending) {
        if (invitePending) return "Calling… tap to cancel";
        if (contact.isInvitable()) return "Tap to invite";
        String label = reasonLabel(contact.reasonCode());
        if (contact.kind() != EntityKind.USER) {
            label = contact.kind() == EntityKind.GROUP ? "Group"
                    : contact.kind() == EntityKind.CHANNEL ? "Channel"
                    : contact.kind() == EntityKind.BOT ? "Bot" : label;
        } else if (contact.callability() == Callability.UNKNOWN && contact.reasonCode().isEmpty()) {
            label = "Callability unknown";
        }
        return "Not invitable — " + label;
    }

    static InviteCandidate candidate(Row row) {
        return new InviteCandidate(row.peerId, row.displayName);
    }
}
