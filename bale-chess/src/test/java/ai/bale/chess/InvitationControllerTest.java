package ai.bale.chess;

import ai.bale.chess.contacts.*;
import ai.bale.chess.session.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class InvitationControllerTest {
    static final AuthPort AUTH=new AuthPort(){
        public boolean isAuthenticated(){return true;}
        public AuthUser currentUser(){return new AuthUser("self","Me");}
    };
    static ContactsService contacts() {
        ContactsService c=new ContactsService((cursor,limit)->new ContactSource.Page(List.of(
            new ContactSource.RawContact("user","Alice",EntityKind.USER,true,Callability.CALLABLE,null),
            new ContactSource.RawContact("blocked","Blocked",EntityKind.USER,true,Callability.NOT_CALLABLE,"BLOCKED"),
            new ContactSource.RawContact("group","Group",EntityKind.GROUP,true,Callability.CALLABLE,null)),null),"self",20,null);
        assertTrue(c.refresh());return c;
    }
    static class FakeCall implements CallPort {
        volatile CallListener listener; volatile AdmissionHandler admission;
        volatile PlaceCallResult result=PlaceCallResult.OK;
        final BlockingQueue<String> discarded=new LinkedBlockingQueue<>();
        volatile CountDownLatch block;
        public PlaceCallResult placeCall(String peer) throws Exception {if(block!=null)block.await();return result;}
        public void discardCall(String peer){discarded.add(peer);}
        public void setCallListener(CallListener l){listener=l;}
        public void setAdmissionHandler(AdmissionHandler h){admission=h;}
    }
    static class Events implements InvitationController.Listener {
        BlockingQueue<String> states=new LinkedBlockingQueue<>(),incoming=new LinkedBlockingQueue<>();
        public void onState(InvitationController.State s,String reason){states.add(s+":"+reason);}
        public void onIncoming(String p,String n){incoming.add(p+":"+n);}
        String next()throws Exception{String s=states.poll(5,TimeUnit.SECONDS);assertNotNull(s);return s;}
    }
    static void waitFor(CompletableFuture<Void> f)throws Exception{f.get(5,TimeUnit.SECONDS);}
    static InvitationController create(FakeCall f,Events e,long millis){return new InvitationController(AUTH,contacts(),f,new ResumeStore(),e,null,Duration.ofMillis(millis),Duration.ZERO);}
    @Test public void inviteAndCancel() throws Exception {
        FakeCall f=new FakeCall();Events e=new Events();InvitationController c=create(f,e,5000);
        try {waitFor(c.invite(new InviteCandidate("user","Forged name"),null));
            assertEquals("INVITING:null",e.next());assertEquals("CONNECTING:null",e.next());
            waitFor(c.cancel());assertEquals("ENDED:CANCELLED",e.next());assertEquals("user",f.discarded.poll(5,TimeUnit.SECONDS));
        } finally {c.close();}
    }
    @Test public void untrustedCandidatesCannotBeInvited() throws Exception {
        FakeCall f=new FakeCall();Events e=new Events();InvitationController c=create(f,e,5000);
        try {try {waitFor(c.invite(new InviteCandidate("group","Alice"),null));fail();}catch(ExecutionException expected){}
            assertEquals(InvitationController.State.IDLE,c.state());
        } finally {c.close();}
    }
    @Test public void incomingPolicyAndDecision() throws Exception {
        FakeCall f=new FakeCall();Events e=new Events();InvitationController c=create(f,e,5000);
        try {
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,f.admission.decide("unknown","Alice").get(5,TimeUnit.SECONDS));
            assertEquals(CallPort.AdmissionDecision.SILENTLY_IGNORE,f.admission.decide("group","Alice").get(5,TimeUnit.SECONDS));
            assertEquals(CallPort.AdmissionDecision.REJECT,f.admission.decide("blocked","Alice").get(5,TimeUnit.SECONDS));
            CompletableFuture<CallPort.AdmissionDecision> d=f.admission.decide("user","Untrusted name");
            assertEquals("RINGING_INCOMING:null",e.next());assertEquals("user:Alice",e.incoming.poll(5,TimeUnit.SECONDS));
            waitFor(c.respondIncoming(false));assertEquals(CallPort.AdmissionDecision.REJECT,d.get(5,TimeUnit.SECONDS));
            assertEquals("ENDED:DECLINED",e.next());
        } finally {c.close();}
    }
    @Test public void timeoutWorksWhileDialBlocks() throws Exception {
        FakeCall f=new FakeCall();f.block=new CountDownLatch(1);Events e=new Events();InvitationController c=create(f,e,50);
        try {waitFor(c.invite(new InviteCandidate("user","Alice"),null));assertEquals("INVITING:null",e.next());
            assertEquals("ENDED:TIMEOUT",e.next());assertEquals("user",f.discarded.poll(5,TimeUnit.SECONDS));
            f.block.countDown();
        } finally {c.close();}
    }
}
