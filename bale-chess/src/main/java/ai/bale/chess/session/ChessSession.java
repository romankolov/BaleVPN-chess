package ai.bale.chess.session;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.protocol.Codes;
import ai.bale.chess.transport.ReliableChannel;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Top-level, Android-free game session: contacts → invitation → Bale call →
 * reliable channel → authoritative match → chat → teardown.
 *
 * <p>Role asymmetry: the peer that <em>places</em> the call is the joiner
 * ({@link MatchSession.Role#JOINER}); the peer that <em>accepts</em> is the
 * host and runs the authoritative {@code GameServer}. Calls are always private
 * peer calls; the core never dials groups or channels.</p>
 *
 * <p>Listener callbacks run on this class's worker thread (never on a JNI or
 * UI thread). UI layers must marshal them to the Android main thread.</p>
 */
public final class ChessSession implements AutoCloseable {
    public static final Duration DEFAULT_RING_TIMEOUT = Duration.ofSeconds(45);
    public static final Duration DEFAULT_CALL_SPACING = Duration.ofSeconds(5);

    public enum State { IDLE, INVITING, RINGING_INCOMING, CONNECTING, IN_GAME, RECONNECTING, ENDED }

    public interface Listener {
        default void onStateChanged(State state, String reasonCode) {}
        default void onIncomingInvitation(IncomingInvitation invitation) {}
        default void onIncomingResolved(boolean accepted) {}
        default void onMatchReady(MatchSession match) {}
        default void onError(String code, String message) {}
    }

    private final AuthPort auth;
    private final ContactsService contacts;
    private final CallPort calls;
    private final ResumeStore resumeStore;
    private final Listener listener;
    private final MatchSession.Listener matchListener;
    private final long ringMillis;
    private final long callSpacingMillis;

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "bale-chess-session");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService dialer = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "bale-chess-dial");
        thread.setDaemon(true);
        return thread;
    });

    private volatile State state = State.IDLE;
    private volatile MatchSession match;
    private volatile IncomingInvitation incomingInvitation;
    private String stateReason = "";
    private String peer;
    private String resumeGameId;
    private MatchSession.Role role;
    private CompletableFuture<CallPort.AdmissionDecision> pendingAdmission;
    private ScheduledFuture<?> timeout;
    private long lastAttempt = Long.MIN_VALUE;
    private long generation;
    private boolean closed;
    private boolean dialPending;

    public ChessSession(AuthPort auth, ContactsService contacts, CallPort calls,
                        ResumeStore resumeStore, Listener listener,
                        MatchSession.Listener matchListener) {
        this(auth, contacts, calls, resumeStore, listener, matchListener,
                DEFAULT_RING_TIMEOUT, DEFAULT_CALL_SPACING);
    }

    public ChessSession(AuthPort auth, ContactsService contacts, CallPort calls,
                        ResumeStore resumeStore, Listener listener,
                        MatchSession.Listener matchListener, Duration ringTimeout,
                        Duration callSpacing) {
        this.auth = Objects.requireNonNull(auth, "auth");
        this.contacts = Objects.requireNonNull(contacts, "contacts");
        this.calls = Objects.requireNonNull(calls, "calls");
        this.resumeStore = resumeStore;
        this.listener = listener == null ? new Listener() {} : listener;
        this.matchListener = matchListener == null ? new MatchSession.Listener() {} : matchListener;
        this.ringMillis = Objects.requireNonNull(ringTimeout, "ring timeout").toMillis();
        this.callSpacingMillis = Objects.requireNonNull(callSpacing, "call spacing").toMillis();
        if (ringMillis <= 0) throw new IllegalArgumentException("ring timeout must be positive");
        if (callSpacingMillis < 0) throw new IllegalArgumentException("call spacing must not be negative");

        calls.setAdmissionHandler((peerId, displayName) -> {
            CompletableFuture<CallPort.AdmissionDecision> decision = new CompletableFuture<>();
            if (!execute(() -> incoming(peerId, displayName, decision))) {
                decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            }
            return decision;
        });
        calls.setCallListener(new CallPort.CallListener() {
            @Override public void onConnected(String peerId, ReliableChannel channel) {
                if (!execute(() -> connected(peerId, channel)) && channel != null) channel.close();
            }
            @Override public void onDisconnected(String peerId, String reason) {
                execute(() -> terminal(peerId, Codes.END_CHANNEL_ENDED));
            }
            @Override public void onFailed(String peerId, CallPort.PlaceCallResult reason) {
                execute(() -> terminal(peerId, mapFailure(reason)));
            }
        });
    }

    public State state() { return state; }

    /** Reason code for the current (or terminal) state. */
    public String stateReason() { return stateReason; }

    public ContactsService contacts() { return contacts; }

    /** The live match, or {@code null} before the handshake completes. */
    public MatchSession match() { return match; }

    public IncomingInvitation incomingInvitation() { return incomingInvitation; }

    // ── outgoing invitation ─────────────────────────────────────────────

    public CompletableFuture<Void> invite(InviteCandidate candidate) {
        return invite(candidate, null);
    }

    /** Places a private Bale call. The game itself starts only after the call
     *  connects, the reliable channel is up, and hello/welcome/state complete.
     *
     * @param resumeGameId optional previously interrupted host game id */
    public CompletableFuture<Void> invite(InviteCandidate candidate, String resumeGameId) {
        return submit(() -> {
            if (closed) throw new IllegalStateException("session closed");
            if (state != State.IDLE && state != State.ENDED) {
                throw new IllegalStateException("a call is already active");
            }
            if (dialPending) throw new IllegalStateException("previous dial is still settling");
            Objects.requireNonNull(candidate, "candidate");
            if (!auth.isAuthenticated() || auth.currentUser() == null) {
                throw new IllegalStateException("not authenticated");
            }
            // Re-validate against the live core list: the UI holds a snapshot
            // that may be stale or forged.
            InviteCandidate eligible = null;
            for (InviteCandidate current : contacts.list("")) {
                if (current.peerId().equals(candidate.peerId())) {
                    eligible = current;
                    break;
                }
            }
            if (eligible == null) throw new IllegalArgumentException("not an eligible contact");
            long now = System.nanoTime();
            if (lastAttempt != Long.MIN_VALUE
                    && now - lastAttempt < TimeUnit.MILLISECONDS.toNanos(callSpacingMillis)) {
                listener.onError(Codes.END_RATE_LIMITED, "please wait before inviting again");
                throw new IllegalStateException("call attempts are rate limited");
            }
            lastAttempt = now;
            peer = eligible.peerId();
            role = MatchSession.Role.JOINER;
            this.resumeGameId = resumeGameId;
            incomingInvitation = null;
            transition(State.INVITING, "");
            armTimeout();
            final long attempt = ++generation;
            final String target = peer;
            dialPending = true;
            try {
                dialer.execute(() -> {
                    CallPort.PlaceCallResult result;
                    try {
                        result = calls.placeCall(target);
                    } catch (Exception ex) {
                        result = CallPort.PlaceCallResult.TRANSPORT;
                    }
                    final CallPort.PlaceCallResult finalResult = result;
                    boolean queued = execute(() -> {
                        dialPending = false;
                        if (attempt != generation) {
                            // A timed-out dial may complete after discard; make
                            // sure a late success is cleaned up.
                            if (finalResult == CallPort.PlaceCallResult.OK) calls.discardCall(target);
                            return;
                        }
                        if (state != State.INVITING) return;
                        if (finalResult != CallPort.PlaceCallResult.OK) {
                            finish(mapFailure(finalResult), true);
                            return;
                        }
                        transition(State.CONNECTING, "");
                    });
                    if (!queued && finalResult == CallPort.PlaceCallResult.OK) calls.discardCall(target);
                });
            } catch (RejectedExecutionException ex) {
                dialPending = false;
                finish(Codes.END_CLOSED, true);
                throw new IllegalStateException("session closed", ex);
            }
        });
    }

    // ── incoming invitation ─────────────────────────────────────────────

    public CompletableFuture<Void> respondIncoming(final boolean accept) {
        return submit(() -> {
            if (state != State.RINGING_INCOMING || pendingAdmission == null) {
                throw new IllegalStateException("no incoming call");
            }
            CompletableFuture<CallPort.AdmissionDecision> decision = pendingAdmission;
            pendingAdmission = null;
            incomingInvitation = null;
            if (accept) {
                transition(State.CONNECTING, "");
                decision.complete(CallPort.AdmissionDecision.ACCEPT);
            } else {
                decision.complete(CallPort.AdmissionDecision.REJECT);
                listener.onIncomingResolved(false);
                finish(Codes.END_DECLINED, true);
            }
        });
    }

    /** Cancel a ringing/outgoing call, or hang up an active one. */
    public CompletableFuture<Void> hangUp() {
        return submit(() -> {
            if (state == State.IDLE || state == State.ENDED) return;
            if (pendingAdmission != null) {
                pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);
                pendingAdmission = null;
                incomingInvitation = null;
            }
            boolean inGame = state == State.IN_GAME || state == State.RECONNECTING;
            finish(inGame ? Codes.END_CLOSED : Codes.END_CANCELLED, true);
        });
    }

    // ── internals ───────────────────────────────────────────────────────

    private void incoming(String peerId, String displayName,
                          CompletableFuture<CallPort.AdmissionDecision> decision) {
        if (closed || !auth.isAuthenticated() || auth.currentUser() == null
                || (state != State.IDLE && state != State.ENDED)) {
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            return;
        }
        String self = auth.currentUser().peerId();
        if (peerId == null || peerId.isEmpty() || peerId.equals(self)) {
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            return;
        }
        Contact known = null;
        for (Contact contact : contacts.allContacts("")) {
            if (contact.peerId().equals(peerId)) {
                known = contact;
                break;
            }
        }
        if (known == null) {
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            return;
        }
        if (known.kind() != EntityKind.USER) {
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            listener.onError(Codes.NOT_A_PLAYER, "incoming call from a non-player contact ignored");
            return;
        }
        if (known.callability() == Callability.NOT_CALLABLE) {
            decision.complete(CallPort.AdmissionDecision.REJECT);
            listener.onError(known.reasonCode(), "incoming call from an ineligible contact");
            return;
        }
        if (known.callability() != Callability.CALLABLE) {
            // Unknown eligibility is not invitable and not auto-admitted.
            decision.complete(CallPort.AdmissionDecision.SILENTLY_IGNORE);
            listener.onError(Codes.CALLABILITY_UNKNOWN, "incoming call from an unverified contact");
            return;
        }
        peer = peerId;
        role = MatchSession.Role.HOST;
        pendingAdmission = decision;
        IncomingInvitation invitation = new IncomingInvitation(peerId,
                known.displayName().isEmpty() ? displayName : known.displayName(), known);
        incomingInvitation = invitation;
        transition(State.RINGING_INCOMING, "");
        armTimeout();
        listener.onIncomingInvitation(invitation);
    }

    private void connected(String peerId, ReliableChannel channel) {
        if (closed || (state != State.CONNECTING && state != State.INVITING)
                || !Objects.equals(peer, peerId) || channel == null || !channel.isOpen()) {
            if (channel != null) channel.close();
            return;
        }
        if (state == State.INVITING) transition(State.CONNECTING, "");
        AuthUser user = auth.currentUser();
        if (!auth.isAuthenticated() || user == null) {
            channel.close();
            finish(Codes.END_NOT_AUTHENTICATED, true);
            return;
        }
        MatchSession.Listener wrapped = new MatchSession.Listener() {
            @Override public void onState(MatchSession.State next) {
                matchListener.onState(next);
                execute(() -> {
                    if (next == MatchSession.State.IN_GAME && state == State.CONNECTING) {
                        cancelTimeout();
                        transition(State.IN_GAME, "");
                    } else if (next == MatchSession.State.IN_GAME && state == State.RECONNECTING) {
                        transition(State.IN_GAME, "");
                    } else if (next == MatchSession.State.RECONNECTING && state == State.IN_GAME) {
                        transition(State.RECONNECTING, "");
                    } else if (next == MatchSession.State.ENDED && state != State.ENDED) {
                        finish(Codes.END_CHANNEL_ENDED, true);
                    }
                });
            }
            @Override public void onSnapshot(GameSnapshot snapshot) { matchListener.onSnapshot(snapshot); }
            @Override public void onReject(String code, String message) { matchListener.onReject(code, message); }
            @Override public void onDrawOffer() { matchListener.onDrawOffer(); }
            @Override public void onDrawResponse(boolean accepted, String reason) {
                matchListener.onDrawResponse(accepted, reason);
            }
            @Override public void onRematchOffer() { matchListener.onRematchOffer(); }
            @Override public void onRematchResponse(boolean accepted) {
                matchListener.onRematchResponse(accepted);
            }
            @Override public void onChat(ChatMessage message) { matchListener.onChat(message); }
            @Override public void onError(String code, String message) {
                listener.onError(code, message);
                matchListener.onError(code, message);
            }
            @Override public void onEnded(String reason) {
                matchListener.onEnded(reason);
                execute(() -> {
                    if (state != State.ENDED && state != State.IDLE) finish(reason, true);
                });
            }
        };
        MatchSession next = new MatchSession(role, user.peerId(), user.displayName(), peer,
                channel, wrapped, resumeStore, resumeGameId);
        match = next;
        listener.onMatchReady(next);
        next.start().whenComplete((unused, error) -> {
            if (error != null) execute(() -> finish(Codes.END_CHANNEL_ENDED, true));
        });
    }

    private void terminal(String peerId, String reason) {
        if (Objects.equals(peer, peerId) && state != State.ENDED && state != State.IDLE) {
            finish(reason, false);
        }
    }

    private void armTimeout() {
        cancelTimeout();
        timeout = worker.schedule(() -> {
            if (pendingAdmission != null) {
                pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);
                pendingAdmission = null;
                incomingInvitation = null;
            }
            finish(Codes.END_TIMEOUT, true);
        }, ringMillis, TimeUnit.MILLISECONDS);
    }

    private void cancelTimeout() {
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
    }

    private void finish(String reason, boolean discard) {
        if (state == State.ENDED) return;
        generation++;
        cancelTimeout();
        if (pendingAdmission != null) {
            pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);
            pendingAdmission = null;
        }
        incomingInvitation = null;
        MatchSession current = match;
        match = null;
        if (current != null) current.close();
        String oldPeer = peer;
        stateReason = reason == null ? "" : reason;
        transition(State.ENDED, stateReason);
        if (discard && oldPeer != null) {
            try {
                calls.discardCall(oldPeer);
            } catch (RuntimeException ex) {
                listener.onError(Codes.TRANSPORT, "could not discard the call");
            }
        }
    }

    private void transition(State next, String reason) {
        state = next;
        if (reason != null && !reason.isEmpty()) stateReason = reason;
        listener.onStateChanged(next, stateReason);
    }

    private static String mapFailure(CallPort.PlaceCallResult result) {
        if (result == null) return Codes.END_CHANNEL_ENDED;
        switch (result) {
            case OK: return "";
            case REJECTED: return Codes.END_REJECTED;
            case NO_PEER: return Codes.END_NO_PEER;
            case NOT_AUTHENTICATED: return Codes.END_NOT_AUTHENTICATED;
            default: return Codes.END_CHANNEL_ENDED;
        }
    }

    private boolean execute(Runnable action) {
        try {
            worker.execute(action);
            return true;
        } catch (RejectedExecutionException ex) {
            return false;
        }
    }

    private CompletableFuture<Void> submit(Action action) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (!execute(() -> {
            try {
                if (closed) throw new IllegalStateException("session closed");
                action.run();
                result.complete(null);
            } catch (Exception ex) {
                result.completeExceptionally(ex);
            }
        })) {
            result.completeExceptionally(new IllegalStateException("session closed"));
        }
        return result;
    }

    @Override public void close() {
        execute(() -> {
            if (closed) return;
            closed = true;
            cancelTimeout();
            if (pendingAdmission != null) {
                pendingAdmission.complete(CallPort.AdmissionDecision.REJECT);
                pendingAdmission = null;
            }
            finish(Codes.END_CLOSED, true);
            incomingInvitation = null;
            dialer.shutdownNow();
            worker.shutdown();
        });
    }

    private interface Action { void run() throws Exception; }
}
