package ai.bale.chess.session;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.chat.ChatService;
import ai.bale.chess.chess.ChessGame;
import ai.bale.chess.chess.GameServer;
import ai.bale.chess.chess.MoveResult;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.protocol.ProtocolCodec;
import ai.bale.chess.protocol.ProtocolMessage;
import ai.bale.chess.protocol.SequenceTracker;
import ai.bale.chess.transport.FrameCodec;
import ai.bale.chess.transport.ReliableChannel;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** One connected application channel, not a call manager. The caller must only
 * construct this after authenticating the peer and establishing a reliable
 * channel. All mutable state and callbacks are serialized on a daemon worker;
 * applications must marshal callbacks to their UI thread. This class does not
 * create calls, authenticate peers, restore a broken channel, or persist games. */
public final class MatchSession implements AutoCloseable {
    public enum Role { HOST, JOINER }
    public enum State { CONNECTING, IN_GAME, RECONNECTING, ENDED }
    public interface Listener {
        default void onState(State state) {}
        default void onSnapshot(GameSnapshot snapshot) {}
        default void onReject(String code, String message) {}
        default void onDrawOffer() {}
        default void onDrawResponse(boolean accepted, String reason) {}
        default void onRematchOffer() {}
        default void onRematchResponse(boolean accepted) {}
        default void onChat(ChatMessage message) {}
        default void onError(String code, String message) {}
    }
    private static final Gson GSON = new Gson();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "bale-chess-match"); t.setDaemon(true); return t;
    });
    private final ReliableChannel channel;
    private final Role role;
    private final String selfId, selfName, remoteId;
    private final Listener listener;
    private final ChatService chat;
    private final ResumeStore resumeStore;
    private final String requestedResume;
    private String peerResume;
    private final SequenceTracker incoming = new SequenceTracker();
    private long outgoing;
    private int missedPongs;
    private final long heartbeatMillis;
    private boolean started, peerHello, welcome, drawLocal, drawRemote, rematchLocal, rematchRemote;
    private volatile State state = State.CONNECTING;
    private volatile GameSnapshot snapshot;
    private volatile PlayerColor color;
    private GameServer server;
    private String remoteName;

    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener) {
        this(role,selfId,selfName,remoteId,channel,listener,null,null);
    }

    /** ResumeStore belongs to the host; requestedResume is sent by the joiner. */
    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener, ResumeStore resumeStore, String requestedResume) {
        this(role,selfId,selfName,remoteId,channel,listener,resumeStore,requestedResume,Duration.ofSeconds(10));
    }

    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener, ResumeStore resumeStore,
                        String requestedResume, Duration heartbeatInterval) {
        heartbeatMillis=Objects.requireNonNull(heartbeatInterval).toMillis();
        if(heartbeatMillis<1) throw new IllegalArgumentException("heartbeat interval must be positive");
        this.resumeStore=resumeStore; this.requestedResume=requestedResume;
        this.role = Objects.requireNonNull(role);
        this.selfId = nonempty(selfId); this.selfName = Objects.requireNonNull(selfName);
        this.remoteId = nonempty(remoteId); this.channel = Objects.requireNonNull(channel);
        this.listener = listener == null ? new Listener() {} : listener;
        this.chat = new ChatService(selfId, new ChatService.Listener() {
            @Override public void onMessage(ChatMessage message) { MatchSession.this.listener.onChat(message); }
            @Override public void onSoftError(String code, String message) { MatchSession.this.listener.onError(code, message); }
        });
        channel.setListener(new ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) { execute(() -> receive(payload)); }
            @Override public void onClosed(String reason) { execute(() -> end(reason)); }
        });
    }
    private static String nonempty(String s) {
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException("peer ID required");
        return s;
    }
    public State state() { return state; }
    public GameSnapshot snapshot() { return snapshot; }
    public PlayerColor color() { return color; }
    public ChatService chat() { return chat; }

    public CompletableFuture<Void> start() { return submit(() -> {
        if (started || !channel.isOpen()) throw new IllegalStateException("already started or channel closed");
        started = true;
        JsonObject p = new JsonObject(); p.addProperty("peerId",selfId); p.addProperty("playerName",selfName);
        if(requestedResume!=null) p.addProperty("resumeGameId",requestedResume);
        send("hello", null, p);
        worker.scheduleAtFixedRate(this::heartbeat,heartbeatMillis,heartbeatMillis,TimeUnit.MILLISECONDS);
        if (peerHello && role == Role.HOST) openGame();
    }); }

    public CompletableFuture<Void> move(String uci) { return submit(() -> {
        requireGame();
        if (snapshot.gameOver()) throw new IllegalStateException("game over");
        if (snapshot.turn() != color) throw new IllegalStateException("not your turn");
        if (role == Role.HOST) {
            MoveResult r = server.applyMove(color, snapshot.ply()+1, uci, null, null);
            if (!r.accepted()) { listener.onReject(r.code(),r.message()); return; }
            if (drawLocal) withdraw();
            publishState();
        } else {
            ChessGame speculative = replay(snapshot);
            ChessGame.MoveValidation validation = speculative.validateUci(uci);
            if (!validation.ok()) { listener.onReject(validation.code(),validation.message()); return; }
            speculative.applyUci(uci);
            if (drawLocal) withdraw();
            JsonObject p=new JsonObject(); p.addProperty("ply",snapshot.ply()+1); p.addProperty("uci",uci);
            p.addProperty("fenAfter",speculative.fen()); p.addProperty("stateHash",speculative.stateHash());
            send("move",snapshot.gameId(),p);
        }
    }); }
    public CompletableFuture<Void> resign() { return submit(() -> {
        requireGame(); if (snapshot.gameOver()) throw new IllegalStateException("game over");
        if (role == Role.HOST) { server.resign(color); publishState(); }
        else send("resign",snapshot.gameId(),new JsonObject());
    }); }
    public CompletableFuture<Void> offerDraw() { return submit(() -> {
        requireGame(); if(snapshot.gameOver() || drawLocal || drawRemote) throw new IllegalStateException("draw offer unavailable");
        drawLocal=true; send("draw_offer",snapshot.gameId(),new JsonObject());
    }); }
    public CompletableFuture<Void> respondDraw(boolean accept) { return submit(() -> {
        requireGame(); if(!drawRemote || snapshot.gameOver()) throw new IllegalStateException("no draw offer");
        drawRemote=false; JsonObject p=new JsonObject(); p.addProperty("accept",accept);
        send("draw_response",snapshot.gameId(),p);
        if(accept && role==Role.HOST){server.agreeDraw(); publishState();}
    }); }
    public CompletableFuture<Void> offerRematch() { return submit(() -> {
        requireGame(); if(!snapshot.gameOver() || rematchLocal || rematchRemote) throw new IllegalStateException("rematch unavailable");
        rematchLocal=true; send("rematch_offer",snapshot.gameId(),new JsonObject());
    }); }
    public CompletableFuture<Void> respondRematch(boolean accept) { return submit(() -> {
        requireGame(); if(!rematchRemote || !snapshot.gameOver()) throw new IllegalStateException("no rematch offer");
        rematchRemote=false; JsonObject p=new JsonObject();p.addProperty("accept",accept);
        send("rematch_response",snapshot.gameId(),p);
        if(accept && role==Role.HOST) newGame(color.opposite());
    }); }
    public CompletableFuture<Void> sendChat(String text) { return submit(() -> {
        requireGame(); chat.send(text,(id,clean)->{
            JsonObject p=new JsonObject(); p.addProperty("msgId",id); p.addProperty("text",clean);
            return send("chat",snapshot.gameId(),p);
        });
    }); }
    public CompletableFuture<Void> requestSnapshot() { return submit(() -> {
        requireGame(); if(role==Role.HOST) publishState(); else send("sync_request",snapshot.gameId(),new JsonObject());
    }); }
    private void withdraw() throws IOException {
        drawLocal=false; JsonObject p=new JsonObject();p.addProperty("accept",false);p.addProperty("reason","WITHDRAWN");
        send("draw_response",snapshot.gameId(),p);
    }
    private void openGame() throws IOException {
        GameServer saved=resumeStore==null || peerResume==null ? null : resumeStore.take(remoteId,peerResume);
        if(saved==null) {newGame(PlayerColor.BLACK);return;}
        server=saved;color=server.hostColor();
        JsonObject p=welcomePayload(server, true);
        send("welcome",server.gameId(),p);welcome=true;publishState();
    }
    private void newGame(PlayerColor hostColor) throws IOException {
        server=new GameServer(UUID.randomUUID().toString(),hostColor,selfName,remoteName);
        color=hostColor; drawLocal=drawRemote=rematchLocal=rematchRemote=false;
        JsonObject p=welcomePayload(server, false);
        send("welcome",server.gameId(),p); welcome=true; publishState();
    }
    private JsonObject welcomePayload(GameServer game, boolean resumed) {
        GameSnapshot s=game.snapshot();JsonObject p=new JsonObject();
        p.addProperty("assignedColor",game.joinerColor().name());p.addProperty("hostColor",game.hostColor().name());
        p.addProperty("fen",s.fen());p.addProperty("whiteName",s.whiteName());p.addProperty("blackName",s.blackName());
        p.addProperty("resumed",resumed);return p;
    }
    private void publishState() throws IOException {
        snapshot=server.snapshot(); if(snapshot.gameOver()) {drawLocal=false;drawRemote=false;}
        listener.onSnapshot(snapshot);
        JsonObject p=GSON.toJsonTree(snapshot).getAsJsonObject();p.remove("gameId");
        send("state",snapshot.gameId(),p);
        if(peerHello && welcome && state!=State.IN_GAME){state=State.IN_GAME;listener.onState(state);}
    }
    private long send(String type,String gameId,JsonObject p) throws IOException {
        long next=outgoing+1; if(next<=0) throw new IOException("sequence exhausted");
        byte[] bytes=ProtocolCodec.encode(new ProtocolMessage(1,type,gameId,next,p));
        if(bytes.length>FrameCodec.MAX_PAYLOAD) throw new IOException("frame too large");
        channel.send(bytes); outgoing=next; return next;
    }
    private void receive(byte[] bytes) {
        if(state==State.ENDED) return;
        try {
            if(bytes.length>FrameCodec.MAX_PAYLOAD) throw new IllegalArgumentException("oversized message");
            ProtocolMessage m=ProtocolCodec.decode(bytes);
            SequenceTracker.Outcome order=incoming.inspect(m.seq());
            if(order==SequenceTracker.Outcome.DUPLICATE) {
                if(role==Role.HOST && server!=null) publishState();
                return;
            }
            if(order==SequenceTracker.Outcome.GAP) {
                if(role==Role.JOINER && m.type().equals("state") && welcome) incoming.resetAfterSnapshot(m.seq());
                else if(role==Role.HOST && server!=null) {incoming.resetAfterSnapshot(m.seq());publishState();return;}
                else if(role==Role.JOINER && snapshot!=null) {send("sync_request",snapshot.gameId(),new JsonObject());return;}
                else throw new IllegalArgumentException("sequence gap during handshake");
            }
            handle(m);
        } catch (Exception ex) {
            listener.onError("PROTOCOL_ERROR", "invalid session message or transport failure");
            end("protocol error"); channel.close();
        }
    }
    private void handle(ProtocolMessage m) throws Exception {
        if(m.type().equals("hello")) {
            if(peerHello || !remoteId.equals(required(m,"peerId"))) throw new IllegalArgumentException("unexpected peer");
            remoteName=required(m,"playerName"); peerHello=true;
            peerResume=m.string("resumeGameId");
            if(role==Role.HOST && started) openGame();
            return;
        }
        if(!peerHello || !started) throw new IllegalArgumentException("handshake incomplete");
        if(m.type().equals("welcome")) {
            if(role!=Role.JOINER || m.gameId()==null || (welcome && (snapshot==null || !snapshot.gameOver()))) throw new IllegalArgumentException("unexpected welcome");
            color=PlayerColor.fromWire(required(m,"assignedColor")); welcome=true;
            drawLocal=drawRemote=rematchLocal=rematchRemote=false;
            expectedGame=m.gameId(); return;
        }
        if(role==Role.JOINER && m.type().equals("state")) {
            if(!welcome || !Objects.equals(expectedGame,m.gameId())) throw new IllegalArgumentException("wrong game");
            JsonObject snapshotJson=m.payload().deepCopy();snapshotJson.addProperty("gameId",m.gameId());
            GameSnapshot next=GSON.fromJson(snapshotJson,GameSnapshot.class);
            if(next==null || !m.gameId().equals(next.gameId())) throw new IllegalArgumentException("invalid snapshot");
            SnapshotValidator.validate(next,color);
            // Gson constructs objects without invoking their constructor; copy
            // through it to restore the defensive immutable history list.
            next=new GameSnapshot(next.gameId(),next.fen(),next.ply(),next.lastMoveUci(),next.turn(),
                    next.inCheck(),next.gameOver(),next.winner(),next.reason(),next.moveHistoryUci(),
                    next.stateHash(),next.chatCursor(),next.hostColor(),next.whiteName(),next.blackName());
            snapshot=next;if(next.gameOver()){drawLocal=false;drawRemote=false;}
            listener.onSnapshot(next);
            if(state!=State.IN_GAME){state=State.IN_GAME;listener.onState(state);} return;
        }
        requireEstablished(); if(!Objects.equals(snapshot.gameId(),m.gameId())) throw new IllegalArgumentException("wrong game");
        switch(m.type()) {
            case "move":
                if(role!=Role.HOST) throw new IllegalArgumentException("host only");
                long ply=m.longValue("ply",-1); if(ply<1 || ply>Integer.MAX_VALUE) throw new IllegalArgumentException("bad ply");
                MoveResult result=server.applyMove(color.opposite(),(int)ply,required(m,"uci"),required(m,"fenAfter"),required(m,"stateHash"));
                if(result.accepted()) {
                    if(drawRemote) {drawRemote=false;JsonObject withdrawal=new JsonObject();withdrawal.addProperty("accept",false);withdrawal.addProperty("reason","WITHDRAWN");send("draw_response",snapshot.gameId(),withdrawal);listener.onDrawResponse(false,"WITHDRAWN");}
                    publishState();
                }
                else {JsonObject p=new JsonObject();p.addProperty("ref",m.seq());p.addProperty("code",result.code());p.addProperty("message",result.message());send("reject",snapshot.gameId(),p);}
                break;
            case "reject": listener.onReject(required(m,"code"),m.string("message")); break;
            case "resign": if(role!=Role.HOST) throw new IllegalArgumentException("host only");server.resign(color.opposite());publishState();break;
            case "draw_offer": if(snapshot.gameOver() || drawLocal || drawRemote) throw new IllegalArgumentException("invalid draw offer");drawRemote=true;listener.onDrawOffer();break;
            case "draw_response": {
                boolean accepted=requiredBoolean(m,"accept");String reason=m.string("reason");
                if("WITHDRAWN".equals(reason)) {if(accepted || (!drawRemote && !(role==Role.JOINER && drawLocal))) throw new IllegalArgumentException("invalid withdrawal");drawRemote=false;drawLocal=false;}
                else {if(!drawLocal) throw new IllegalArgumentException("unsolicited response");drawLocal=false;}
                listener.onDrawResponse(accepted,reason);
                if(accepted && role==Role.HOST){server.agreeDraw();publishState();} break;
            }
            case "rematch_offer": if(!snapshot.gameOver() || rematchLocal || rematchRemote) throw new IllegalArgumentException("invalid rematch");rematchRemote=true;listener.onRematchOffer();break;
            case "rematch_response": {
                if(!rematchLocal) throw new IllegalArgumentException("unsolicited response");rematchLocal=false;
                boolean accepted=requiredBoolean(m,"accept");listener.onRematchResponse(accepted);
                if(accepted && role==Role.HOST) newGame(color.opposite());break;
            }
            case "chat": chat.receive(required(m,"msgId"),remoteId,required(m,"text"),m.seq(),0);break;
            case "sync_request": if(role!=Role.HOST) throw new IllegalArgumentException("host only");publishState();break;
            case "ping": {JsonObject p=new JsonObject(); p.add("timestamp",m.payload().get("timestamp"));send("pong",snapshot.gameId(),p);break;}
            case "pong":
                missedPongs=0;
                if(state==State.RECONNECTING) {
                    if(role==Role.HOST)publishState();
                    else send("sync_request",snapshot.gameId(),new JsonObject());
                }
                break;
            case "bye": end("peer left");channel.close();break;
            default: throw new IllegalArgumentException("unknown type");
        }
    }
    private String expectedGame;
    private static String required(ProtocolMessage m,String field) {
        if(!m.payload().has(field) || !m.payload().get(field).isJsonPrimitive() || !m.payload().getAsJsonPrimitive(field).isString()) throw new IllegalArgumentException("invalid field");
        return m.string(field);
    }
    private static boolean requiredBoolean(ProtocolMessage m,String field) {
        if(!m.payload().has(field) || !m.payload().get(field).isJsonPrimitive() || !m.payload().getAsJsonPrimitive(field).isBoolean()) throw new IllegalArgumentException("invalid field");
        return m.bool(field,false);
    }
    private static ChessGame replay(GameSnapshot s) {
        ChessGame game=new ChessGame();for(String uci:s.moveHistoryUci())game.applyUci(uci);return game;
    }
    private void heartbeat() {
        if(snapshot==null || state==State.ENDED) return;
        try {
            if(++missedPongs>=3 && state==State.IN_GAME) {state=State.RECONNECTING;listener.onState(state);}
            JsonObject p=new JsonObject();p.addProperty("timestamp",System.currentTimeMillis());
            send("ping",snapshot.gameId(),p);
        } catch(IOException ex) { listener.onError("TRANSPORT","heartbeat failed");end("transport failure");channel.close(); }
    }
    private void requireGame() { if(state!=State.IN_GAME || snapshot==null) throw new IllegalStateException("not in game"); }
    private void requireEstablished() { if((state!=State.IN_GAME && state!=State.RECONNECTING) || snapshot==null) throw new IllegalStateException("not in game"); }
    private void end(String reason) { if(state==State.ENDED)return;
        if(role==Role.HOST && resumeStore!=null && server!=null && !server.isGameOver()) resumeStore.save(remoteId,server);
        state=State.ENDED;listener.onState(state);worker.shutdown(); }
    private void execute(Runnable r) { try {worker.execute(r);} catch(RejectedExecutionException ignored) {} }
    private CompletableFuture<Void> submit(Checked action) {
        CompletableFuture<Void> result=new CompletableFuture<>();
        try {worker.execute(()->{try{action.run();result.complete(null);}catch(Exception ex){result.completeExceptionally(ex);}});}
        catch(RejectedExecutionException ex){result.completeExceptionally(ex);}return result;
    }
    @Override public void close() { execute(()->{try{if(snapshot!=null)send("bye",snapshot.gameId(),new JsonObject());}catch(IOException ignored){}end("closed");channel.close();}); }
    private interface Checked { void run() throws Exception; }
}
