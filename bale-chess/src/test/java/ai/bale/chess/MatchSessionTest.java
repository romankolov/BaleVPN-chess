package ai.bale.chess;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.model.ResultReason;
import ai.bale.chess.session.MatchSession;
import ai.bale.chess.transport.LoopbackChannel;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import static org.junit.Assert.*;

/** In-process transport only. These tests do not exercise Bale or JNI. */
public class MatchSessionTest {
    static class Events implements MatchSession.Listener {
        final BlockingQueue<GameSnapshot> snapshots=new LinkedBlockingQueue<>();
        final BlockingQueue<String> events=new LinkedBlockingQueue<>();
        final BlockingQueue<ChatMessage> chat=new LinkedBlockingQueue<>();
        public void onSnapshot(GameSnapshot s){snapshots.add(s);}
        public void onState(MatchSession.State s){if(s==MatchSession.State.ENDED)events.add("ended");}
        public void onDrawOffer(){events.add("draw");}
        public void onDrawResponse(boolean a,String r){events.add("draw:"+a+":"+r);}
        public void onRematchOffer(){events.add("rematch");}
        public void onRematchResponse(boolean a){events.add("rematch:"+a);}
        public void onChat(ChatMessage c){chat.add(c);}
        public void onError(String c,String m){events.add("error:"+c);}
        public void onReject(String c,String m){events.add("reject:"+c);}
        GameSnapshot next() throws Exception {GameSnapshot s=snapshots.poll(5,TimeUnit.SECONDS);assertNotNull("snapshot",s);return s;}
        String event() throws Exception {String e=events.poll(5,TimeUnit.SECONDS);assertNotNull("event",e);return e;}
    }
    static class Pair implements AutoCloseable {
        final Events hostEvents=new Events(), joinEvents=new Events();
        final MatchSession host, join;
        Pair() throws Exception {
            LoopbackChannel[] c=LoopbackChannel.pair();
            host=new MatchSession(MatchSession.Role.HOST,"h","Host","j",c[0],hostEvents);
            join=new MatchSession(MatchSession.Role.JOINER,"j","Joiner","h",c[1],joinEvents);
            waitFor(host.start());waitFor(join.start());
            hostEvents.next();joinEvents.next();
        }
        void move(MatchSession who,String uci) throws Exception {
            waitFor(who.move(uci));GameSnapshot h=hostEvents.next(),j=joinEvents.next();
            assertEquals(h.fen(),j.fen());assertEquals(h.stateHash(),j.stateHash());
            assertEquals(h.ply(),j.ply());
        }
        public void close(){host.close();join.close();}
    }
    static void waitFor(CompletableFuture<Void> f)throws Exception{f.get(5,TimeUnit.SECONDS);}

    @Test public void completeGameChatResignationAndRematch() throws Exception {
        try(Pair p=new Pair()) {
            assertEquals(PlayerColor.WHITE,p.join.color()); assertEquals(PlayerColor.BLACK,p.host.color());
            try {p.join.snapshot().moveHistoryUci().add("e2e4");fail("history must be immutable");}
            catch (UnsupportedOperationException expected) {}
            waitFor(p.join.sendChat(" hello "));
            assertEquals("hello",p.hostEvents.chat.poll(5,TimeUnit.SECONDS).text());
            p.move(p.join,"f2f3");p.move(p.host,"e7e5");p.move(p.join,"g2g4");p.move(p.host,"d8h4");
            assertEquals(ResultReason.CHECKMATE,p.join.snapshot().reason());
            String old=p.host.snapshot().gameId();
            waitFor(p.join.offerRematch());assertEquals("rematch",p.hostEvents.event());
            waitFor(p.host.respondRematch(true));assertEquals("rematch:true",p.joinEvents.event());
            p.hostEvents.next();p.joinEvents.next();
            assertNotEquals(old,p.join.snapshot().gameId());assertEquals(PlayerColor.WHITE,p.host.color());
            p.move(p.host,"e2e4");
            waitFor(p.join.resign());p.hostEvents.next();p.joinEvents.next();
            assertEquals(ResultReason.RESIGNATION,p.join.snapshot().reason());
        }
    }
    @Test public void drawDeclineWithdrawAndAccept() throws Exception {
        try(Pair p=new Pair()) {
            waitFor(p.join.offerDraw());assertEquals("draw",p.hostEvents.event());
            waitFor(p.host.respondDraw(false));assertEquals("draw:false:null",p.joinEvents.event());
            waitFor(p.join.offerDraw());assertEquals("draw",p.hostEvents.event());
            p.move(p.join,"e2e4");assertEquals("draw:false:WITHDRAWN",p.hostEvents.event());
            waitFor(p.host.offerDraw());assertEquals("draw",p.joinEvents.event());
            waitFor(p.join.respondDraw(true));assertEquals("draw:true:null",p.hostEvents.event());
            p.hostEvents.next();p.joinEvents.next();
            assertEquals(ResultReason.DRAW_AGREEMENT,p.join.snapshot().reason());
        }
    }
    @Test public void illegalMoveDoesNotChangePositionAndResync() throws Exception {
        try(Pair p=new Pair()) {
            String before=p.join.snapshot().fen();waitFor(p.join.move("e2e5"));
            assertEquals("reject:ILLEGAL_MOVE",p.joinEvents.event());assertEquals(before,p.host.snapshot().fen());
            waitFor(p.join.requestSnapshot());p.hostEvents.next();p.joinEvents.next();
            assertEquals(before,p.join.snapshot().fen());
        }
    }
    @Test public void hostOwnedResumeAndExpiry() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(1000);
        ai.bale.chess.session.ResumeStore store=new ai.bale.chess.session.ResumeStore(java.time.Duration.ofMinutes(10),clock::get);
        Events h1=new Events(),j1=new Events(); LoopbackChannel[] c=LoopbackChannel.pair();
        MatchSession host=new MatchSession(MatchSession.Role.HOST,"h","Host","j",c[0],h1,store,null);
        MatchSession join=new MatchSession(MatchSession.Role.JOINER,"j","Joiner","h",c[1],j1,null,null);
        waitFor(host.start());waitFor(join.start());h1.next();j1.next();
        waitFor(join.move("e2e4"));h1.next();j1.next();
        String id=host.snapshot().gameId(), fen=host.snapshot().fen();
        c[1].close();assertEquals("ended",h1.event());assertEquals("ended",j1.event());
        Events h2=new Events(),j2=new Events();LoopbackChannel[] d=LoopbackChannel.pair();
        MatchSession host2=new MatchSession(MatchSession.Role.HOST,"h","Host","j",d[0],h2,store,null);
        MatchSession join2=new MatchSession(MatchSession.Role.JOINER,"j","Joiner","h",d[1],j2,null,id);
        waitFor(host2.start());waitFor(join2.start());h2.next();j2.next();
        assertEquals(id,join2.snapshot().gameId());assertEquals(fen,join2.snapshot().fen());
        waitFor(host2.move("e7e5"));h2.next();j2.next();
        d[0].close();assertEquals("ended",h2.event());assertEquals("ended",j2.event());
        clock.addAndGet(600_001);
        Events h3=new Events(),j3=new Events();LoopbackChannel[] e=LoopbackChannel.pair();
        MatchSession host3=new MatchSession(MatchSession.Role.HOST,"h","Host","j",e[0],h3,store,null);
        MatchSession join3=new MatchSession(MatchSession.Role.JOINER,"j","Joiner","h",e[1],j3,null,id);
        waitFor(host3.start());waitFor(join3.start());h3.next();j3.next();
        assertNotEquals(id,join3.snapshot().gameId());assertEquals(0,join3.snapshot().ply());
        host3.close();join3.close();
    }
    @Test public void resumeStoreRejectsDifferentPeer() {
        ai.bale.chess.session.ResumeStore store=new ai.bale.chess.session.ResumeStore();
        ai.bale.chess.chess.GameServer game=new ai.bale.chess.chess.GameServer("id",PlayerColor.BLACK,"h","j");
        store.save("j",game); assertNull(store.take("impostor","id"));assertSame(game,store.take("j","id"));
    }
    @Test public void hostileMoveDuplicateAndGapNeverForcePosition() throws Exception {
        LoopbackChannel[] channels=LoopbackChannel.pair();Events events=new Events();
        BlockingQueue<ai.bale.chess.protocol.ProtocolMessage> messages=new LinkedBlockingQueue<>();
        channels[1].setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            public void onFrame(byte[] bytes){try{messages.add(ai.bale.chess.protocol.ProtocolCodec.decode(bytes));}catch(Exception e){throw new RuntimeException(e);}}
            public void onClosed(String reason){}
        });
        MatchSession host=new MatchSession(MatchSession.Role.HOST,"h","host","j",channels[0],events);
        waitFor(host.start()); assertEquals("hello",messages.poll(5,TimeUnit.SECONDS).type());
        com.google.gson.JsonObject hello=new com.google.gson.JsonObject();hello.addProperty("peerId","j");hello.addProperty("playerName","joiner");
        channels[1].send(ai.bale.chess.protocol.ProtocolCodec.encode(new ai.bale.chess.protocol.ProtocolMessage(1,"hello",null,1,hello)));
        assertEquals("welcome",messages.poll(5,TimeUnit.SECONDS).type());
        assertEquals("state",messages.poll(5,TimeUnit.SECONDS).type());events.next();
        String id=host.snapshot().gameId(),before=host.snapshot().fen();
        com.google.gson.JsonObject move=new com.google.gson.JsonObject();move.addProperty("ply",1);move.addProperty("uci","e2e5");move.addProperty("fenAfter","crafted");move.addProperty("stateHash","crafted");
        byte[] bad=ai.bale.chess.protocol.ProtocolCodec.encode(new ai.bale.chess.protocol.ProtocolMessage(1,"move",id,2,move));
        channels[1].send(bad);ai.bale.chess.protocol.ProtocolMessage rejection=messages.poll(5,TimeUnit.SECONDS);
        assertEquals("reject",rejection.type());assertEquals("ILLEGAL_MOVE",rejection.string("code"));assertEquals(before,host.snapshot().fen());
        channels[1].send(bad);assertEquals("state",messages.poll(5,TimeUnit.SECONDS).type());assertEquals(0,host.snapshot().ply());
        channels[1].send(ai.bale.chess.protocol.ProtocolCodec.encode(new ai.bale.chess.protocol.ProtocolMessage(1,"move",id,4,move)));
        assertEquals("state",messages.poll(5,TimeUnit.SECONDS).type());assertEquals(0,host.snapshot().ply());
        host.close();
    }
    @Test public void heartbeatEntersReconnectingThenRecoversWithSnapshot() throws Exception {
        LoopbackChannel[] channels=LoopbackChannel.pair();
        BlockingQueue<MatchSession.State> states=new LinkedBlockingQueue<>();
        channels[1].setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
            public void onFrame(byte[] p) {}
            public void onClosed(String r) {}
        });
        MatchSession host=new MatchSession(MatchSession.Role.HOST,"h","Host","j",channels[0],new MatchSession.Listener(){
            public void onState(MatchSession.State state){states.add(state);}
        },null,null,java.time.Duration.ofMillis(40));
        try {
            waitFor(host.start());com.google.gson.JsonObject hello=new com.google.gson.JsonObject();
            hello.addProperty("peerId","j");hello.addProperty("playerName","Joiner");
            channels[1].send(ai.bale.chess.protocol.ProtocolCodec.encode(new ai.bale.chess.protocol.ProtocolMessage(1,"hello",null,1,hello)));
            assertEquals(MatchSession.State.IN_GAME,states.poll(5,TimeUnit.SECONDS));
            assertEquals(MatchSession.State.RECONNECTING,states.poll(5,TimeUnit.SECONDS));
            com.google.gson.JsonObject pong=new com.google.gson.JsonObject();pong.addProperty("timestamp",1);
            channels[1].send(ai.bale.chess.protocol.ProtocolCodec.encode(new ai.bale.chess.protocol.ProtocolMessage(1,"pong",host.snapshot().gameId(),2,pong)));
            assertEquals(MatchSession.State.IN_GAME,states.poll(5,TimeUnit.SECONDS));
        } finally {host.close();}
    }
}
