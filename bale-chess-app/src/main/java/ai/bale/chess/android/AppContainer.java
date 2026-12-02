package ai.bale.chess.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.contacts.Contact;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.session.AuthPort;
import ai.bale.chess.session.AuthUser;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.IncomingInvitation;
import ai.bale.chess.session.MatchSession;
import ai.bale.chess.session.ResumeStore;
import ai.bale.proxy.bale.BaleAuthNative;
import ai.bale.proxy.bale.BaleSignalingNative;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Process-scoped application graph: Bale auth/signaling, the chess core
 * session, contacts and the JNI call adapter.
 *
 * <p>Lives on {@link android.app.Application} on purpose: a rotation re-binds
 * the activity listeners without touching the live call. No Bale token, phone
 * number or peer secret is logged here.
 */
public final class AppContainer {

    /** UI sink. All callbacks are delivered on the main thread. */
    public interface Listener {
        void onAuthChanged(boolean authenticated);
        void onSessionState(ChessSession.State state, String reasonCode);
        void onIncomingInvitation(IncomingInvitation invitation);
        void onIncomingResolved(boolean accepted);
        void onMatchReady(MatchSession match);
        void onMatchState(MatchSession.State state);
        void onSnapshot(GameSnapshot snapshot);
        void onReject(String code, String message);
        void onDrawOffer();
        void onDrawResponse(boolean accepted, String reason);
        void onRematchOffer();
        void onRematchResponse(boolean accepted);
        void onChat(ChatMessage message);
        void onError(String code, String message);
        void onMatchEnded(String reason);
        void onContactsChanged(List<InviteCandidate> invitable, List<Contact> all);
        void onContactsError(String code, String message);
    }

    public static final class AuthStart {
        public final String transactionHash;
        public final boolean registered;

        AuthStart(String transactionHash, boolean registered) {
            this.transactionHash = transactionHash;
            this.registered = registered;
        }
    }

    public static final class AuthResult {
        public final boolean authenticated;
        public final boolean needsSignup;
        public final String transactionHash;
        public final String error;

        private AuthResult(boolean authenticated, boolean needsSignup, String transactionHash, String error) {
            this.authenticated = authenticated;
            this.needsSignup = needsSignup;
            this.transactionHash = transactionHash;
            this.error = error;
        }

        static AuthResult authenticated() { return new AuthResult(true, false, null, ""); }
        static AuthResult needsSignup(String tx) { return new AuthResult(false, true, tx, ""); }
        static AuthResult failed(String message) { return new AuthResult(false, false, null, message); }
    }

    private static volatile AppContainer instance;

    public static AppContainer get(Context context) {
        AppContainer local = instance;
        if (local == null) {
            synchronized (AppContainer.class) {
                if (instance == null) instance = new AppContainer(context.getApplicationContext());
                local = instance;
            }
        }
        return local;
    }

    private static final String PREFS = "bale_chess";
    private static final String TOKEN_KEY = "access_token";
    private static final long AUTH_TIMEOUT_SECONDS = 60;

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "bale-chess-app");
        thread.setDaemon(true);
        return thread;
    });

    private final ResumeStore resumeStore = new ResumeStore();
    private final Map<String, String> lastGameByPeer = new ConcurrentHashMap<>();

    private volatile Listener ui;
    private volatile long signaling;
    private volatile AuthUser user;
    private volatile ChessSession session;
    private volatile NativeCallPort calls;
    private volatile ContactsService contacts;
    private volatile boolean connecting;
    private volatile String lastError = "";

    private AppContainer(Context app) {
        this.app = app;
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ─── lifecycle / identity ───────────────────────────────────

    public void setListener(Listener listener) { this.ui = listener; }

    public boolean isAuthenticated() { return user != null && signaling != 0L; }

    public boolean hasStoredToken() { return !prefs.getString(TOKEN_KEY, "").isEmpty(); }

    public String selfPeerId() { AuthUser current = user; return current == null ? "" : current.peerId(); }

    public String selfDisplayName() { AuthUser current = user; return current == null ? "" : current.displayName(); }

    public String lastError() { return lastError; }

    /** Connects the stored session (no-op with no token). Safe from any thread. */
    public void start() {
        if (!hasStoredToken()) return;
        work.execute(this::connectInternal);
    }

    /** Reconnects after the process was backgrounded. */
    public void reconnect() {
        if (isAuthenticated()) return;
        if (!hasStoredToken()) return;
        work.execute(this::connectInternal);
    }

    // ─── auth ───────────────────────────────────────────────────

    public CompletableFuture<AuthStart> startPhoneAuth(String phone) {
        CompletableFuture<String> raw = new CompletableFuture<>();
        try {
            BaleAuthNative.nativeStartPhoneAuth(phone, NativeAwait.continuation(raw));
        } catch (RuntimeException | LinkageError failure) {
            raw.completeExceptionally(new IllegalStateException("Native transport unavailable"));
        }
        return raw.orTimeout(AUTH_TIMEOUT_SECONDS, TimeUnit.SECONDS).thenApply(value -> {
            if (value == null) throw new IllegalStateException("Could not reach Bale. Try again.");
            int split = value.indexOf(':');
            if (split <= 0) throw new IllegalStateException("Unexpected auth response");
            return new AuthStart(value.substring(0, split), "1".equals(value.substring(split + 1)));
        });
    }

    public CompletableFuture<AuthResult> submitOtp(String transactionHash, String code) {
        return authCall(future -> BaleAuthNative.nativeSubmitOtp(transactionHash, code,
                NativeAwait.continuation(future)));
    }

    public CompletableFuture<AuthResult> submitSignupName(String transactionHash, String name) {
        return authCall(future -> BaleAuthNative.nativeSubmitSignupName(transactionHash, name,
                NativeAwait.continuation(future)));
    }

    private CompletableFuture<AuthResult> authCall(java.util.function.Consumer<CompletableFuture<String>> call) {
        CompletableFuture<String> raw = new CompletableFuture<>();
        try {
            call.accept(raw);
        } catch (RuntimeException | LinkageError failure) {
            raw.completeExceptionally(new IllegalStateException("Native transport unavailable"));
        }
        return raw.orTimeout(AUTH_TIMEOUT_SECONDS, TimeUnit.SECONDS).thenApply(value -> {
            if (value == null) return AuthResult.failed("Could not reach Bale. Try again.");
            if (value.startsWith("AUTH:")) {
                persistToken(value.substring("AUTH:".length()));
                work.execute(this::connectInternal);
                return AuthResult.authenticated();
            }
            if (value.startsWith("NEEDS_SIGNUP:")) {
                return AuthResult.needsSignup(value.substring("NEEDS_SIGNUP:".length()));
            }
            return AuthResult.failed("Unexpected auth response");
        }).exceptionally(failure -> AuthResult.failed(messageOf(failure)));
    }

    private void persistToken(String token) {
        prefs.edit().putString(TOKEN_KEY, Base64.encodeToString(
                token.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)).apply();
    }

    private String storedToken() {
        String encoded = prefs.getString(TOKEN_KEY, "");
        if (encoded.isEmpty()) return "";
        try {
            return new String(Base64.decode(encoded, Base64.NO_WRAP), StandardCharsets.UTF_8);
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    public void signOut() {
        work.execute(() -> {
            long handle = signaling;
            if (handle != 0L) {
                try {
                    CompletableFuture<kotlin.Unit> done = new CompletableFuture<>();
                    BaleSignalingNative.nativeSignOut(handle, NativeAwait.continuation(done));
                    done.get(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // Best effort: the local token is dropped regardless.
                }
            }
            teardown();
            prefs.edit().remove(TOKEN_KEY).apply();
            post(listener -> listener.onAuthChanged(false));
        });
    }

    // ─── core accessors ─────────────────────────────────────────

    public ChessSession session() { return session; }

    public ContactsService contacts() { return contacts; }

    public ResumeStore resumeStore() { return resumeStore; }

    /** Invites a classified contact, resuming the interrupted game if any. */
    public CompletableFuture<Void> invite(InviteCandidate candidate) {
        ChessSession active = session;
        if (active == null) {
            return failed("Not connected to Bale yet");
        }
        String resume = lastGameByPeer.get(candidate.peerId());
        return active.invite(candidate, resume == null || resume.isEmpty() ? null : resume);
    }

    public void refreshContacts() {
        ContactsService live = contacts;
        if (live == null) return;
        work.execute(() -> {
            live.refresh();
            if (!live.isExhausted()) live.loadMore();
        });
    }

    // ─── connection internals ───────────────────────────────────

    private void connectInternal() {
        synchronized (this) {
            if (connecting || isAuthenticated()) return;
            connecting = true;
        }
        try {
            if (storedToken().isEmpty()) {
                post(listener -> listener.onAuthChanged(false));
                return;
            }
            long handle = ensureSignaling();
            if (handle == 0L) {
                fail("AUTH_REQUIRED", "Sign in to Bale first");
                return;
            }
            Boolean connected = awaitBoolean(BaleSignalingNative::nativeConnect, handle);
            if (connected == null || !connected) {
                fail("CONNECTION", "Could not connect to Bale");
                return;
            }
            String selfId = awaitString((h, cont) -> BaleSignalingNative.nativeWhoami(h, cont), handle);
            if (selfId == null || selfId.isEmpty()) {
                fail("AUTH_REQUIRED", "Bale session expired — sign in again");
                return;
            }
            String displayName = awaitString(
                    (h, cont) -> BaleSignalingNative.nativeFetchDisplayName(h, selfId, cont), handle);
            AuthUser resolved = new AuthUser(selfId, displayName == null ? "" : displayName);
            user = resolved;
            buildCore(handle, resolved);
            post(listener -> listener.onAuthChanged(true));
            refreshContacts();
        } catch (Exception | LinkageError failure) {
            fail("CONNECTION", messageOf(failure instanceof LinkageError
                    ? new IllegalStateException("Native transport unavailable") : failure));
        } finally {
            connecting = false;
        }
    }

    private synchronized long ensureSignaling() {
        if (signaling != 0L) return signaling;
        BaleSignalingNative.JavaTokenStore store = new BaleSignalingNative.JavaTokenStore() {
            @Override public byte[] load() {
                String token = storedToken();
                return token.isEmpty() ? null : token.getBytes(StandardCharsets.UTF_8);
            }

            @Override public void save(byte[] bytes) {
                if (bytes == null) return;
                prefs.edit().putString(TOKEN_KEY, Base64.encodeToString(bytes, Base64.NO_WRAP)).apply();
            }

            @Override public void clear() { prefs.edit().remove(TOKEN_KEY).apply(); }
        };
        BaleSignalingNative.SignalingObserver observer = new BaleSignalingNative.SignalingObserver() {
            @Override public void onAuthExpired() {
                user = null;
                prefs.edit().remove(TOKEN_KEY).apply();
                post(listener -> listener.onAuthChanged(false));
            }

            @Override public void onProtocolObsolete() {
                fail("PROTOCOL_OBSOLETE", "This Bale version is not supported");
            }

            @Override public void onCallEnded(String peerId, int endReasonCode) {
                // ChessSession owns per-call state; nothing to do here.
            }

            @Override public void onContactsChanged() { refreshContacts(); }
        };
        signaling = BaleSignalingNative.nativeCreate(store, observer);
        return signaling;
    }

    private synchronized void buildCore(long handle, AuthUser resolved) {
        if (session != null) return;
        NativeContactSource source = new NativeContactSource(handle);
        contacts = new ContactsService(source, resolved.peerId(), 60, new ContactsService.Listener() {
            @Override public void onContactsChanged(List<InviteCandidate> inviteCandidates,
                                                    List<Contact> allContacts) {
                post(listener -> listener.onContactsChanged(inviteCandidates, allContacts));
            }

            @Override public void onError(String code, String message) {
                post(listener -> listener.onContactsError(code, message));
            }
        });
        try {
            calls = new NativeCallPort(handle);
        } catch (RuntimeException | LinkageError failure) {
            fail("CALL_TRANSPORT", "Native call transport unavailable");
            return;
        }
        session = new ChessSession(new AuthPort() {
            @Override public AuthUser currentUser() { return user; }
            @Override public boolean isAuthenticated() { return AppContainer.this.isAuthenticated(); }
        }, contacts, calls, resumeStore, new ChessSession.Listener() {
            @Override public void onStateChanged(ChessSession.State state, String reasonCode) {
                post(listener -> listener.onSessionState(state, reasonCode));
            }

            @Override public void onIncomingInvitation(IncomingInvitation invitation) {
                post(listener -> listener.onIncomingInvitation(invitation));
            }

            @Override public void onIncomingResolved(boolean accepted) {
                post(listener -> listener.onIncomingResolved(accepted));
            }

            @Override public void onMatchReady(MatchSession match) {
                post(listener -> listener.onMatchReady(match));
            }

            @Override public void onError(String code, String message) {
                fail(code, message);
            }
        }, new MatchSession.Listener() {
            @Override public void onState(MatchSession.State state) {
                post(listener -> listener.onMatchState(state));
            }

            @Override public void onSnapshot(GameSnapshot snapshot) {
                if (snapshot != null && !snapshot.gameOver()) {
                    // Remember the host game id so a re-invite can resume.
                    lastGameByPeer.put(snapshotRemotePeer(snapshot), snapshot.gameId());
                }
                post(listener -> listener.onSnapshot(snapshot));
            }

            @Override public void onReject(String code, String message) {
                post(listener -> listener.onReject(code, message));
            }

            @Override public void onDrawOffer() { post(Listener::onDrawOffer); }

            @Override public void onDrawResponse(boolean accepted, String reason) {
                post(listener -> listener.onDrawResponse(accepted, reason));
            }

            @Override public void onRematchOffer() { post(Listener::onRematchOffer); }

            @Override public void onRematchResponse(boolean accepted) {
                post(listener -> listener.onRematchResponse(accepted));
            }

            @Override public void onChat(ChatMessage message) {
                post(listener -> listener.onChat(message));
            }

            @Override public void onError(String code, String message) { fail(code, message); }

            @Override public void onEnded(String reason) {
                post(listener -> listener.onMatchEnded(reason));
            }
        });
    }

    private String snapshotRemotePeer(GameSnapshot snapshot) {
        ChessSession active = session;
        MatchSession match = active == null ? null : active.match();
        return match == null ? "" : match.remoteId();
    }

    private void teardown() {
        ChessSession active = session;
        session = null;
        calls = null;
        contacts = null;
        user = null;
        if (active != null) {
            try {
                active.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        if (signaling != 0L) {
            BaleSignalingNative.nativeDestroy(signaling);
            signaling = 0L;
        }
        lastGameByPeer.clear();
    }

    // ─── helpers ────────────────────────────────────────────────

    private interface StringCall {
        void call(long handle, ai.bale.proxy.NativeContinuation<String> continuation);
    }

    private Boolean awaitBoolean(BooleanCall call, long handle) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        call.call(handle, NativeAwait.continuation(future));
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (Exception failure) {
            return null;
        }
    }

    private interface BooleanCall {
        void call(long handle, ai.bale.proxy.NativeContinuation<Boolean> continuation);
    }

    private String awaitString(StringCall call, long handle) {
        CompletableFuture<String> future = new CompletableFuture<>();
        call.call(handle, NativeAwait.continuation(future));
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (Exception failure) {
            return null;
        }
    }

    private void fail(String code, String message) {
        lastError = message == null ? code : message;
        post(listener -> listener.onError(code, lastError));
    }

    private CompletableFuture<Void> failed(String message) {
        CompletableFuture<Void> out = new CompletableFuture<>();
        out.completeExceptionally(new IllegalStateException(message));
        return out;
    }

    private void post(java.util.function.Consumer<Listener> action) {
        main.post(() -> {
            Listener listener = ui;
            if (listener != null) {
                try {
                    action.accept(listener);
                } catch (RuntimeException ignored) {
                    // A dead activity must not break the session.
                }
            }
        });
    }

    private static String messageOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String message = cause.getMessage();
        return message == null || message.isEmpty() ? "Unexpected failure" : message;
    }
}
