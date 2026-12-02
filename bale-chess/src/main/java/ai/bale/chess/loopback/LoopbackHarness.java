package ai.bale.chess.loopback;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.session.AuthPort;
import ai.bale.chess.session.AuthUser;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.IncomingInvitation;
import ai.bale.chess.session.MatchSession;
import ai.bale.chess.session.ResumeStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Two {@link ChessSession} instances over {@link LoopbackCallNetwork}.
 *
 * <p><strong>Loopback test harness — not a Bale connection.</strong> It exists
 * so complete games, chat, resign/rematch and reconnect recovery can be tested
 * on a plain JVM without Bale accounts. It is also the engine behind
 * {@code ./gradlew :bale-chess:loopbackDemo}.</p>
 */
public final class LoopbackHarness implements AutoCloseable {
    public static final class Peer {
        private final String peerId;
        private final String name;
        private final ChessSession session;
        private final List<String> states = Collections.synchronizedList(new ArrayList<>());
        private final List<GameSnapshot> snapshots = Collections.synchronizedList(new ArrayList<>());
        private final List<ChatMessage> chat = Collections.synchronizedList(new ArrayList<>());
        private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        private final List<String> rejects = Collections.synchronizedList(new ArrayList<>());
        private final List<String> signals = Collections.synchronizedList(new ArrayList<>());
        private final AtomicReference<IncomingInvitation> incoming = new AtomicReference<>();

        Peer(String peerId, String name, ChessSession session) {
            this.peerId = peerId;
            this.name = name;
            this.session = session;
        }

        public String peerId() { return peerId; }
        public String name() { return name; }
        public ChessSession session() { return session; }
        public List<String> states() { return states; }
        public List<GameSnapshot> snapshots() { return snapshots; }
        public List<ChatMessage> chat() { return chat; }
        public List<String> errors() { return errors; }
        public List<String> rejects() { return rejects; }
        /** Draw/rematch offers and responses, in arrival order. */
        public List<String> signals() { return signals; }
        public IncomingInvitation incoming() { return incoming.get(); }

        public GameSnapshot snapshot() {
            synchronized (snapshots) {
                return snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1);
            }
        }

        public MatchSession match() {
            return session.match();
        }

        public InviteCandidate candidateFor(Peer other) {
            return new InviteCandidate(other.peerId, other.name);
        }
    }

    private final LoopbackCallNetwork network;
    private final ResumeStore hostResumeStore;
    private final ExecutorService autoAccept = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "bale-chess-auto-accept");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Peer> peers = new ArrayList<>();
    private final boolean automaticAccept;
    private final Duration ringTimeout;

    public LoopbackHarness() {
        this(new LoopbackCallNetwork(), new ResumeStore(Duration.ofMinutes(10), System::currentTimeMillis),
                true, Duration.ofSeconds(5));
    }

    public LoopbackHarness(LoopbackCallNetwork network, ResumeStore hostResumeStore,
                           boolean automaticAccept, Duration ringTimeout) {
        this.network = network == null ? new LoopbackCallNetwork() : network;
        this.hostResumeStore = hostResumeStore == null
                ? new ResumeStore(Duration.ofMinutes(10), System::currentTimeMillis) : hostResumeStore;
        this.automaticAccept = automaticAccept;
        this.ringTimeout = ringTimeout;
    }

    /** Registers two players, each with the other in their contact list. */
    public PeerPair join(String peerA, String nameA, String peerB, String nameB) {
        Peer a = createPeer(peerA, nameA, peerB, nameB);
        Peer b = createPeer(peerB, nameB, peerA, nameA);
        return new PeerPair(a, b);
    }

    public Peer createPeer(String peerId, String name, String contactId, String contactName) {
        AuthPort auth = new StaticAuth(peerId, name);
        ContactsService contacts = new ContactsService(
                new StaticContacts(contactId, contactName), peerId, 50, null);
        contacts.refresh();
        final Peer[] holder = new Peer[1];
        ChessSession.Listener listener = new ChessSession.Listener() {
            @Override public void onStateChanged(ChessSession.State state, String reason) {
                holder[0].states.add(state + (reason == null || reason.isEmpty() ? "" : ":" + reason));
            }
            @Override public void onIncomingInvitation(IncomingInvitation invitation) {
                holder[0].incoming.set(invitation);
                if (automaticAccept) {
                    autoAccept.execute(() -> holder[0].session.respondIncoming(true));
                }
            }
            @Override public void onError(String code, String message) {
                holder[0].errors.add(code + ":" + message);
            }
        };
        MatchSession.Listener matchListener = new MatchSession.Listener() {
            @Override public void onSnapshot(GameSnapshot snapshot) { holder[0].snapshots.add(snapshot); }
            @Override public void onChat(ChatMessage message) { holder[0].chat.add(message); }
            @Override public void onDrawOffer() { holder[0].signals.add("draw"); }
            @Override public void onDrawResponse(boolean accepted, String reason) {
                holder[0].signals.add("draw:" + accepted + ":" + reason);
            }
            @Override public void onRematchOffer() { holder[0].signals.add("rematch"); }
            @Override public void onRematchResponse(boolean accepted) {
                holder[0].signals.add("rematch:" + accepted);
            }
            @Override public void onReject(String code, String message) {
                holder[0].rejects.add(code + ":" + message);
            }
            @Override public void onError(String code, String message) {
                holder[0].errors.add(code + ":" + message);
            }
        };
        ChessSession session = new ChessSession(auth, contacts, network.endpoint(peerId),
                hostResumeStore, listener, matchListener, ringTimeout, Duration.ZERO);
        Peer peer = new Peer(peerId, name, session);
        holder[0] = peer;
        peers.add(peer);
        return peer;
    }

    public LoopbackCallNetwork network() {
        return network;
    }

    public ResumeStore hostResumeStore() {
        return hostResumeStore;
    }

    public void close() {
        for (Peer peer : peers) {
            try {
                peer.session.close();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        autoAccept.shutdownNow();
        network.close();
    }

    public static final class PeerPair {
        private final Peer a;
        private final Peer b;

        PeerPair(Peer a, Peer b) {
            this.a = a;
            this.b = b;
        }

        public Peer a() { return a; }
        public Peer b() { return b; }
    }

    private static final class StaticAuth implements AuthPort {
        private final AuthUser user;

        StaticAuth(String peerId, String name) {
            this.user = new AuthUser(peerId, name);
        }

        @Override public AuthUser currentUser() { return user; }
        @Override public boolean isAuthenticated() { return true; }
    }

    /** Contact fixture standing in for decoded native metadata. */
    private static final class StaticContacts implements ContactSource {
        private final String peerId;
        private final String name;

        StaticContacts(String peerId, String name) {
            this.peerId = peerId;
            this.name = name;
        }

        @Override public Page fetch(String cursor, int limit) {
            if (cursor != null) return new Page(List.of(), null);
            return new Page(List.of(new RawContact(peerId, name, EntityKind.USER, true,
                    Callability.CALLABLE, "PRIVATE_USER")), null);
        }
    }
}
