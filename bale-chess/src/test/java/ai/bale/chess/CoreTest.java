package ai.bale.chess;

import ai.bale.chess.chess.*;
import ai.bale.chess.model.*;
import ai.bale.chess.contacts.*;
import ai.bale.chess.transport.FrameCodec;
import ai.bale.chess.protocol.ProtocolCodec;
import ai.bale.chess.chat.ChatService;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class CoreTest {
    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static GameServer server() { return new GameServer("g", PlayerColor.BLACK, "host", "joiner"); }
    private static void move(GameServer s, PlayerColor c, String u) {
        MoveResult r = s.applyMove(c, s.snapshot().ply() + 1, u, null, null);
        assertTrue(u + ": " + r.code() + " " + r.message(), r.accepted());
    }
    @Test public void illegalAndOutOfTurnNeverMutate() {
        GameServer s = server(); String fen = s.snapshot().fen();
        assertEquals("UNAUTHORIZED", s.applyMove(PlayerColor.BLACK, 1, "e7e5", null, null).code());
        assertEquals("ILLEGAL_MOVE", s.applyMove(PlayerColor.WHITE, 1, "e2e5", null, null).code());
        assertEquals("OUT_OF_ORDER", s.applyMove(PlayerColor.WHITE, 2, "e2e4", null, null).code());
        assertEquals("HASH_MISMATCH", s.applyMove(PlayerColor.WHITE, 1, "e2e4", null, "wrong").code());
        assertEquals(fen, s.snapshot().fen());
        s.game().applyUci("e2e4");
        assertEquals(fen, s.snapshot().fen());
    }
    @Test public void checkmateAndGameOver() {
        GameServer s=server();
        move(s,PlayerColor.WHITE,"f2f3"); move(s,PlayerColor.BLACK,"e7e5");
        move(s,PlayerColor.WHITE,"g2g4"); move(s,PlayerColor.BLACK,"d8h4");
        assertEquals(ResultReason.CHECKMATE,s.snapshot().reason());
        assertEquals(Winner.BLACK,s.snapshot().winner());
        assertEquals("GAME_OVER",s.applyMove(PlayerColor.WHITE,5,"e2e4",null,null).code());
        assertEquals(4,s.game().sanMoves().size());
    }
    @Test public void promotionMustBeExplicit() {
        ChessGame g=new ChessGame("4k3/P7/8/8/8/8/8/4K3 w - - 0 1");
        assertEquals("BAD_PROMOTION",g.validateUci("a7a8").code());
        assertFalse(g.validateUci("a7a8k").ok());
        assertTrue(g.validateUci("a7a8n").ok());
        g.applyUci("a7a8n");
        assertTrue(g.fen().startsWith("N3k3/"));
    }
    @Test public void pinnedAndCastlingThroughCheckRejected() {
        ChessGame pinned=new ChessGame("4r1k1/8/8/8/8/8/4R3/4K3 w - - 0 1");
        assertFalse(pinned.validateUci("e2d2").ok());
        ChessGame castle=new ChessGame("k4r2/8/8/8/8/8/8/4K2R w K - 0 1");
        assertFalse(castle.validateUci("e1g1").ok());
        ChessGame allowed=new ChessGame("k7/8/8/8/8/8/8/4K2R w K - 0 1");
        assertTrue(allowed.validateUci("e1g1").ok());
    }
    @Test public void enPassant() {
        ChessGame g=new ChessGame();
        for(String u: List.of("e2e4","a7a6","e4e5","d7d5","e5d6")) g.applyUci(u);
        assertTrue(g.fen().startsWith("rnbqkbnr/1pp1pppp/p2P4/8/8/8/PPPP1PPP/"));
    }
    @Test public void automaticDraws() {
        assertEquals(ResultReason.STALEMATE,new ChessGame("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1").status().reason());
        assertEquals(ResultReason.INSUFFICIENT_MATERIAL,new ChessGame("7k/8/8/8/8/8/8/K7 w - - 0 1").status().reason());
        assertEquals(ResultReason.FIFTY_MOVE_RULE,new ChessGame("7k/8/8/8/8/8/R7/K7 w - - 100 1").status().reason());
        GameServer s=server();
        for(int i=0;i<2;i++){ move(s,PlayerColor.WHITE,"g1f3");move(s,PlayerColor.BLACK,"g8f6");move(s,PlayerColor.WHITE,"f3g1");move(s,PlayerColor.BLACK,"f6g8"); }
        assertEquals(ResultReason.THREEFOLD_REPETITION,s.snapshot().reason());
    }
    @Test public void resumeReplaysAndRejectsMismatch() {
        GameServer s=server(); move(s,PlayerColor.WHITE,"e2e4"); move(s,PlayerColor.BLACK,"e7e5");
        GameServer r=new GameServer("g",PlayerColor.BLACK,"host","joiner",s.snapshot().fen(),s.snapshot().moveHistoryUci());
        assertEquals(s.snapshot().stateHash(),r.snapshot().stateHash());
        try { new GameServer("g",PlayerColor.BLACK,"h","j",ChessGame.STANDARD_FEN,s.snapshot().moveHistoryUci()); fail(); } catch(IllegalArgumentException expected) { }
    }
    @Test public void framesFragmentCoalesceAndCap() throws Exception {
        byte[] a=FrameCodec.encode(utf8("hello")), b=FrameCodec.encode(new byte[65536]);
        byte[] combined=new byte[a.length+b.length];System.arraycopy(a,0,combined,0,a.length);System.arraycopy(b,0,combined,a.length,b.length);
        FrameCodec.Decoder d=new FrameCodec.Decoder(); List<byte[]> result=new ArrayList<>();
        for(int i=0;i<combined.length;i+=37) result.addAll(d.accept(combined,i,Math.min(37,combined.length-i)));
        assertEquals(2,result.size());assertArrayEquals(utf8("hello"),result.get(0)); assertEquals(65536,result.get(1).length);
        try {d.accept(ByteBuffer.allocate(4).putInt(65537).array()); fail();} catch(ai.bale.chess.transport.ProtocolException expected) {assertTrue(d.isFailed());}
        try {FrameCodec.encode(new byte[65537]);fail();} catch(ai.bale.chess.transport.ProtocolException expected) {}
    }
    @Test public void protocolStrictEnvelope() throws Exception {
        assertEquals("hello",ProtocolCodec.decode(utf8("{\"v\":1,\"type\":\"hello\",\"seq\":1,\"optional\":3}")).type());
        for(String input : List.of("{\"v\":2,\"type\":\"hello\",\"seq\":1}","{\"v\":1,\"type\":\"hello\",\"seq\":1.5}","{\"v\":1,\"type\":\"hello\",\"seq\":\"1\"}","{v:1,type:hello,seq:1}","{\"v\":1,\"type\":1,\"seq\":1}","{\"v\":1,\"type\":\"hello\",\"seq\":1} trailing")) {
            try {ProtocolCodec.decode(utf8(input));fail(input);} catch(ai.bale.chess.protocol.ProtocolException expected) {}
        }
        try {ProtocolCodec.decode(new byte[]{(byte)0xff});fail();} catch(ai.bale.chess.protocol.ProtocolException expected) {}
    }
    @Test public void contactsAreConservativeAndPaginated() {
        ContactSource source=(cursor,limit)->cursor==null ? new ContactSource.Page(List.of(
            ContactSource.RawContact.user("self","Me",true),
            new ContactSource.RawContact("u","Alice",EntityKind.USER,true,Callability.CALLABLE,null),
            ContactSource.RawContact.user("unknown","Unknown",true),
            new ContactSource.RawContact("group","Group",EntityKind.GROUP,true,Callability.CALLABLE,null),
            ContactSource.RawContact.unknown("ref","Bare",null)),"next") : new ContactSource.Page(List.of(
            new ContactSource.RawContact("u","Alice",EntityKind.USER,true,Callability.NOT_CALLABLE,"BLOCKED"),
            new ContactSource.RawContact("ch","Channel",EntityKind.CHANNEL,true,Callability.CALLABLE,null)),null);
        ContactsService s=new ContactsService(source,"self",20,null); assertTrue(s.refresh());
        assertEquals(1,s.list("").size()); assertEquals("u",s.list("").get(0).peerId());
        assertTrue(s.loadMore());assertTrue(s.isExhausted());assertTrue(s.list("").isEmpty());
        assertEquals("BLOCKED",s.allContacts("Alice").get(0).reasonCode());
        assertEquals(5,s.allContacts("").size());
    }
    @Test public void chatLimitsAndDeduplication() {
        ChatService c=new ChatService("me",null); assertNull(ChatService.sanitize(" \n\t"));
        assertNull(ChatService.sanitize("x".repeat(501)));assertEquals("ab",ChatService.sanitize("a\u0000b"));
        for(int i=0;i<5;i++) assertEquals(ChatService.SendResult.SENT,c.send("x",(id,text)->1));
        assertEquals(ChatService.SendResult.DROPPED_RATE_LIMIT,c.send("x",(id,text)->1));
        assertTrue(c.receive("one","peer","hi",1,0));assertFalse(c.receive("one","peer","hi",2,0));
        assertFalse(c.receive("two","peer","hi",1,0));
    }
    @Test public void sequenceDuplicatesAndGaps() {
        ai.bale.chess.protocol.SequenceTracker s = new ai.bale.chess.protocol.SequenceTracker();
        assertEquals(ai.bale.chess.protocol.SequenceTracker.Outcome.NEXT,s.inspect(1));
        assertEquals(ai.bale.chess.protocol.SequenceTracker.Outcome.DUPLICATE,s.inspect(1));
        assertEquals(ai.bale.chess.protocol.SequenceTracker.Outcome.GAP,s.inspect(3));
        assertEquals(1,s.last());
        s.resetAfterSnapshot(3);
        assertEquals(ai.bale.chess.protocol.SequenceTracker.Outcome.NEXT,s.inspect(4));
    }
    @Test public void customFenSanAndDefensiveCopy() {
        ChessGame g=new ChessGame("4k3/P7/8/8/8/8/8/4K3 w - - 0 1");
        g.applyUci("a7a8q");
        assertEquals(List.of("a8=Q+"),g.copy().sanMoves());
    }
    @Test public void loopbackDeliversInOrderWithThreadPool() throws Exception {
        java.util.concurrent.ExecutorService executor=java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            ai.bale.chess.transport.LoopbackChannel[] pair=ai.bale.chess.transport.LoopbackChannel.pair(executor);
            List<Integer> received=Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.CountDownLatch done=new java.util.concurrent.CountDownLatch(100);
            pair[1].setListener(new ai.bale.chess.transport.ReliableChannel.Listener() {
                public void onFrame(byte[] p) { received.add(ByteBuffer.wrap(p).getInt()); done.countDown(); }
                public void onClosed(String r) {}
            });
            for(int i=0;i<100;i++) pair[0].send(ByteBuffer.allocate(4).putInt(i).array());
            assertTrue(done.await(5,java.util.concurrent.TimeUnit.SECONDS));
            for(int i=0;i<100;i++) assertEquals(i,received.get(i).intValue());
            pair[0].close(); assertFalse(pair[1].isOpen());
        } finally { executor.shutdownNow(); }
    }
}
