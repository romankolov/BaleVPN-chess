package ai.bale.chess;

import ai.bale.chess.contacts.Callability;
import ai.bale.chess.contacts.ContactSource;
import ai.bale.chess.contacts.ContactsService;
import ai.bale.chess.contacts.EntityKind;
import ai.bale.chess.contacts.InviteCandidate;
import ai.bale.chess.session.AuthPort;
import ai.bale.chess.session.AuthUser;
import ai.bale.chess.session.CallPort;
import ai.bale.chess.session.ChessSession;
import ai.bale.chess.session.IncomingInvitation;
import ai.bale.chess.session.ResumeStore;
import ai.bale.chess.transport.ReliableChannel;
import org.junit.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Call/session state machine tests. No real Bale call is involved: the
 *  {@link CallPort} is a fake and the transport never connects. */
public class ChessSessionTest {
    private static final AuthPort AUTH = new AuthPort() {
        @Override public boolean isAuthenticated() { return true; }
        @Override public AuthUser currentUser() { return new AuthUser("self", "Me"); }
    };

    static ContactsService contacts() {
        ContactsService contacts = new ContactsService((cursor, limit) -> new ContactSource.Page(
                List.of(
                        new ContactSource.RawContact("user", "Alice", EntityKind.USER, true,
                                Callability.CALLABLE, null),
                        new ContactSource.RawContact("blocked", "Blocked", EntityKind.USER, true,
                                Callability.NOT_CALLABLE, "BLOCKED"),
                        new ContactSource.RawContact("group", "Group", EntityKind.GROUP, true,
                                Callability.CALLABLE, null),
                        new ContactSource.RawContact("unknownKind", "Mystery", EntityKind.UNKNOWN,
                                false, Callability.UNKNOWN, null)),
                null), "self", 20, null);
        assertTrue(contacts.refresh());
        return contacts;
    }

    static final class FakeCall implements CallPort {
        volatile CallListener listener;
        volatile AdmissionHandler admission;
        volatile PlaceCallResult result = PlaceCallResult.OK;
        final BlockingQueue<String> discarded = new LinkedBlockingQueue<>();
        volatile CountDownLatch block;

        @Override public PlaceCallResult placeCall(String peerId) throws Exception {
            CountDownLatch gate = block;
            if (gate != null) gate.await();
            return result;
        }
        @Override public void discardCall(String peerId) { discarded.add(peerId); }
        @Override public void setCallListener(CallListener listener) { this.listener = listener; }
        @Override public void setAdmissionHandler(AdmissionHandler handler) { this.admission = handler; }
    }

    static final class Events implements ChessSession.Listener {
        final BlockingQueue<String> states = new LinkedBlockingQueue<>();
        final BlockingQueue<String> incoming = new LinkedBlockingQueue<>();
        final AtomicReference<IncomingInvitation> invitation = new AtomicReference<>();

        @Override public void onStateChanged(ChessSession.State state, String reason) {
            states.add(state + ":" + (reason == null ? "" : reason));
        }
        @Override public void onIncomingInvitation(IncomingInvitation value) {
            invitation.set(value);
            incoming.add(value.peerId() + ":" + value.displayName());
        }
        String next() throws Exception {
            String value = states.poll(5, TimeUnit.SECONDS);
            assertNotNull("no state transition", value);
            return value;
        }
    }

    private static ChessSession create(FakeCall calls, Events events, long ringMillis) {
        return new ChessSession(AUTH, contacts(), calls, new ResumeStore(), events, null,
                Duration.ofMillis(ringMillis), Duration.ZERO);
    }

    private static void waitFor(CompletableFuture<Void> future) throws Exception {
        future.get(5, TimeUnit.SECONDS);
    }

    @Test public void inviteThenCancel() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            waitFor(session.invite(new InviteCandidate("user", "Forged display name")));
            assertEquals("INVITING:", events.next());
            assertEquals("CONNECTING:", events.next());
            // The core re-validated against its own contact list; the fake
            // name from the UI never reaches the call port.
            waitFor(session.hangUp());
            assertEquals("ENDED:CANCELLED", events.next());
            assertEquals("user", calls.discarded.poll(5, TimeUnit.SECONDS));
        } finally {
            session.close();
        }
    }

    @Test public void untrustedOrIneligibleCandidatesCannotBeInvited() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            for (String peerId : new String[]{"group", "blocked", "unknownKind", "stranger"}) {
                try {
                    waitFor(session.invite(new InviteCandidate(peerId, "Alice"), null));
                    fail("invited " + peerId);
                } catch (ExecutionException expected) {
                    assertTrue(expected.getCause() instanceof IllegalArgumentException);
                }
                assertEquals(ChessSession.State.IDLE, session.state());
            }
        } finally {
            session.close();
        }
    }

    @Test public void callFailureIsMappedFaithfully() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            calls.result = CallPort.PlaceCallResult.NO_PEER;
            waitFor(session.invite(new InviteCandidate("user", "Alice"), null));
            assertEquals("INVITING:", events.next());
            assertEquals("ENDED:NO_PEER", events.next());
            assertEquals(ChessSession.State.ENDED, session.state());
            assertEquals("NO_PEER", session.stateReason());
        } finally {
            session.close();
        }
    }

    @Test public void incomingPolicyAndDecision() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,
                    calls.admission.decide("stranger", "Alice").get(5, TimeUnit.SECONDS));
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,
                    calls.admission.decide("group", "Group").get(5, TimeUnit.SECONDS));
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,
                    calls.admission.decide("unknownKind", "Mystery").get(5, TimeUnit.SECONDS));
            assertEquals(CallPort.AdmissionDecision.REJECT,
                    calls.admission.decide("blocked", "Blocked").get(5, TimeUnit.SECONDS));
            CompletableFuture<CallPort.AdmissionDecision> decision =
                    calls.admission.decide("user", "Untrusted wire name");
            assertEquals("RINGING_INCOMING:", events.next());
            assertEquals("user:Alice", events.incoming.poll(5, TimeUnit.SECONDS));
            waitFor(session.respondIncoming(false));
            assertEquals(CallPort.AdmissionDecision.REJECT, decision.get(5, TimeUnit.SECONDS));
            assertEquals("ENDED:DECLINED", events.next());
            assertEquals("user", calls.discarded.poll(5, TimeUnit.SECONDS));
        } finally {
            session.close();
        }
    }

    @Test public void incomingAcceptMovesToConnecting() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            CompletableFuture<CallPort.AdmissionDecision> decision =
                    calls.admission.decide("user", "Alice");
            assertEquals("RINGING_INCOMING:", events.next());
            waitFor(session.respondIncoming(true));
            assertEquals(CallPort.AdmissionDecision.ACCEPT, decision.get(5, TimeUnit.SECONDS));
            assertEquals("CONNECTING:", events.next());
            assertEquals(ChessSession.State.CONNECTING, session.state());
        } finally {
            session.close();
        }
    }

    @Test public void ringingTimeoutRejectsAndDiscards() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 80);
        try {
            CompletableFuture<CallPort.AdmissionDecision> decision =
                    calls.admission.decide("user", "Alice");
            assertEquals("RINGING_INCOMING:", events.next());
            assertEquals(CallPort.AdmissionDecision.REJECT, decision.get(5, TimeUnit.SECONDS));
            assertEquals("ENDED:TIMEOUT", events.next());
            assertEquals("user", calls.discarded.poll(5, TimeUnit.SECONDS));
        } finally {
            session.close();
        }
    }

    @Test public void timeoutWorksWhileDialBlocks() throws Exception {
        FakeCall calls = new FakeCall();
        calls.block = new CountDownLatch(1);
        Events events = new Events();
        ChessSession session = create(calls, events, 60);
        try {
            waitFor(session.invite(new InviteCandidate("user", "Alice"), null));
            assertEquals("INVITING:", events.next());
            assertEquals("ENDED:TIMEOUT", events.next());
            assertEquals("user", calls.discarded.poll(5, TimeUnit.SECONDS));
            calls.block.countDown();
        } finally {
            session.close();
        }
    }

    @Test public void incomingIsIgnoredWhileBusy() throws Exception {
        FakeCall calls = new FakeCall();
        calls.block = new CountDownLatch(1);
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            waitFor(session.invite(new InviteCandidate("user", "Alice"), null));
            assertEquals("INVITING:", events.next());
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,
                    calls.admission.decide("user", "Alice").get(5, TimeUnit.SECONDS));
            calls.block.countDown();
        } finally {
            session.close();
        }
    }

    @Test public void channelIsClosedWhenConnectedUnexpectedly() throws Exception {
        FakeCall calls = new FakeCall();
        Events events = new Events();
        ChessSession session = create(calls, events, 5000);
        try {
            AtomicReference<Boolean> closed = new AtomicReference<>(false);
            calls.listener.onConnected("user", new ReliableChannel() {
                @Override public void send(byte[] payload) { }
                @Override public void setListener(Listener listener) { }
                @Override public boolean isOpen() { return true; }
                @Override public void close() { closed.set(true); }
            });
            long deadline = System.currentTimeMillis() + 2000;
            while (!closed.get() && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertTrue("unexpected channel must be closed", closed.get());
            assertEquals(ChessSession.State.IDLE, session.state());
        } finally {
            session.close();
        }
    }
}
