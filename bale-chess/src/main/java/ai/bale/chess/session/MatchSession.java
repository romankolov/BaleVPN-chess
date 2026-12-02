package ai.bale.chess.session;

import ai.bale.chess.chat.ChatMessage;
import ai.bale.chess.chat.ChatService;
import ai.bale.chess.chess.ChessGame;
import ai.bale.chess.chess.GameServer;
import ai.bale.chess.chess.MoveResult;
import ai.bale.chess.model.GameSnapshot;
import ai.bale.chess.model.PlayerColor;
import ai.bale.chess.protocol.Codes;
import ai.bale.chess.protocol.MessageType;
import ai.bale.chess.protocol.ProtocolCodec;
import ai.bale.chess.protocol.ProtocolException;
import ai.bale.chess.protocol.ProtocolMessage;
import ai.bale.chess.protocol.SequenceTracker;
import ai.bale.chess.protocol.SnapshotCodec;
import ai.bale.chess.transport.FrameCodec;
import ai.bale.chess.transport.ReliableChannel;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One connected, authenticated application channel between two players. This
 * is not a call manager: the caller must only construct it after the call is
 * connected and a reliable channel exists. It never places calls, resolves
 * identities or restores a broken channel.
 *
 * <p>Role asymmetry: the call acceptor is {@link Role#HOST} and runs the
 * authoritative {@link GameServer}; the inviter is {@link Role#JOINER} and has
 * no authoritative state. A hostile or buggy joiner cannot force a position:
 * every move is validated by chesslib on the host and answered with either an
 * authoritative {@code state} or a {@code reject}.</p>
 *
 * <p>All mutable state and every listener callback are serialized on a single
 * daemon worker thread. Applications must marshal callbacks to their UI
 * thread.</p>
 */
public final class MatchSession implements AutoCloseable {
    public static final Duration DEFAULT_HEARTBEAT = Duration.ofSeconds(10);
    public static final int MISSED_PONGS_BEFORE_RECONNECT = 3;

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
        /** Terminal callback, exactly once, before {@code onState(ENDED)}. */
        default void onEnded(String reason) {}
    }

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "bale-chess-match");
        thread.setDaemon(true);
        return thread;
    });
    private final ReliableChannel channel;
    private final Role role;
    private final String selfId;
    private final String selfName;
    private final String remoteId;
    private final Listener listener;
    private final ChatService chat;
    private final ResumeStore resumeStore;
    private final String requestedResume;
    private final SequenceTracker incoming = new SequenceTracker();
    private final long heartbeatMillis;

    private long outgoing;
    private int missedPongs;
    private boolean started;
    private boolean peerHello;
    private boolean welcome;
    private boolean drawLocal;
    private boolean drawRemote;
    private boolean rematchLocal;
    private boolean rematchRemote;
    private boolean ended;
    private volatile State state = State.CONNECTING;
    private volatile GameSnapshot snapshot;
    private volatile PlayerColor color;
    private GameServer server;
    private String remoteName = "";
    private String peerResume;
    private String expectedGame;
    private String endReason;

    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener) {
        this(role, selfId, selfName, remoteId, channel, listener, null, null, DEFAULT_HEARTBEAT);
    }

    /** Hosts pass their {@link ResumeStore}; joiners pass the game id they want
     *  resumed (or {@code null}). */
    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener, ResumeStore resumeStore,
                        String requestedResume) {
        this(role, selfId, selfName, remoteId, channel, listener, resumeStore, requestedResume,
                DEFAULT_HEARTBEAT);
    }

    public MatchSession(Role role, String selfId, String selfName, String remoteId,
                        ReliableChannel channel, Listener listener, ResumeStore resumeStore,
                        String requestedResume, Duration heartbeatInterval) {
        this.heartbeatMillis = Objects.requireNonNull(heartbeatInterval).toMillis();
        if (heartbeatMillis < 1) throw new IllegalArgumentException("heartbeat interval must be positive");
        this.resumeStore = resumeStore;
        this.requestedResume = requestedResume;
        this.role = Objects.requireNonNull(role, "role");
        this.selfId = nonEmpty(selfId, "self id");
        this.selfName = selfName == null ? "" : selfName;
        this.remoteId = nonEmpty(remoteId, "remote id");
        this.channel = Objects.requireNonNull(channel, "channel");
        this.listener = listener == null ? new Listener() {} : listener;
        this.chat = new ChatService(selfId, new ChatService.Listener() {
            @Override public void onMessage(ChatMessage message) {
                MatchSession.this.listener.onChat(message);
            }
            @Override public void onSoftError(String code, String message) {
                MatchSession.this.listener.onError(code, message);
            }
        });
        channel.setListener(new ReliableChannel.Listener() {
            @Override public void onFrame(byte[] payload) {
                execute(() -> receive(payload));
            }
            @Override public void onClosed(String reason) {
                execute(() -> end(Codes.END_CHANNEL_ENDED));
            }
            @Override public void onProtocolError(String message) {
                execute(() -> {
                    listener.onError(Codes.PROTOCOL_ERROR, message);
                    end(Codes.END_CHANNEL_ENDED);
                });
            }
        });
    }

    private static String nonEmpty(String value, String what) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(what + " required");
        return value;
    }

    public State state() { return state; }
    public GameSnapshot snapshot() { return snapshot; }
    public PlayerColor color() { return color; }
    public Role role() { return role; }
    public ChatService chat() { return chat; }
    public String endReason() { return endReason; }
    public String remoteName() { return remoteName; }

    /** Peer id authenticated by the call layer for the other player. */
    public String remoteId() { return remoteId; }

    /** Sends {@code hello} and starts the heartbeat. Game state does not exist
     *  until {@code welcome}/{@code state} complete the handshake. */
    public CompletableFuture<Void> start() {
        return submit(() -> {
            if (ended) throw new IllegalStateException("session ended");
            if (started) throw new IllegalStateException("already started");
            if (!channel.isOpen()) throw new IllegalStateException("channel closed");
            started = true;
            JsonObject hello = new JsonObject();
            hello.addProperty("peerId", selfId);
            hello.addProperty("playerName", selfName);
            hello.addProperty("protocolMin", ProtocolCodec.VERSION);
            hello.addProperty("protocolMax", ProtocolCodec.VERSION);
            JsonArray capabilities = new JsonArray();
            capabilities.add("chat");
            capabilities.add("resume");
            capabilities.add("rematch");
            hello.add("capabilities", capabilities);
            if (requestedResume != null) hello.addProperty("resumeGameId", requestedResume);
            if (role == Role.JOINER) hello.addProperty("colorPreference", PlayerColor.WHITE.name());
            send(MessageType.HELLO, null, hello);
            worker.scheduleAtFixedRate(this::heartbeat, heartbeatMillis, heartbeatMillis,
                    TimeUnit.MILLISECONDS);
            if (peerHello && role == Role.HOST) openGame();
        });
    }

    /** Submit a move in UCI form. The joiner only sends; the host validates and
     *  applies. A local illegal move surfaces as {@code onReject} without a
     *  wire round-trip. */
    public CompletableFuture<Void> move(String uci) {
        return submit(() -> {
            GameSnapshot current = requireGame();
            if (current.gameOver()) throw new IllegalStateException("game over");
            if (current.turn() != color) throw new IllegalStateException("not your turn");
            if (role == Role.HOST) {
                MoveResult result = server.applyMove(color, current.ply() + 1, uci, null, null);
                if (!result.accepted()) {
                    listener.onReject(result.code(), result.message());
                    return;
                }
                if (drawLocal) withdrawDraw();
                publishState();
            } else {
                ChessGame speculative = replay(current);
                ChessGame.MoveValidation validation = speculative.validateUci(uci);
                if (!validation.ok()) {
                    listener.onReject(validation.code(), validation.message());
                    return;
                }
                speculative.applyUci(uci);
                if (drawLocal) withdrawDraw();
                JsonObject payload = new JsonObject();
                payload.addProperty("ply", current.ply() + 1);
                payload.addProperty("uci", uci);
                payload.addProperty("fenAfter", speculative.fen());
                payload.addProperty("stateHash", speculative.stateHash());
                send(MessageType.MOVE, current.gameId(), payload);
            }
        });
    }

    public CompletableFuture<Void> resign() {
        return submit(() -> {
            GameSnapshot current = requireEstablished();
            if (current.gameOver()) throw new IllegalStateException("game over");
            if (role == Role.HOST) {
                server.resign(color);
                publishState();
            } else {
                send(MessageType.RESIGN, current.gameId(), new JsonObject());
            }
        });
    }

    public CompletableFuture<Void> offerDraw() {
        return submit(() -> {
            GameSnapshot current = requireGame();
            if (current.gameOver() || drawLocal || drawRemote) {
                throw new IllegalStateException("draw offer unavailable");
            }
            drawLocal = true;
            send(MessageType.DRAW_OFFER, current.gameId(), new JsonObject());
        });
    }

    public CompletableFuture<Void> respondDraw(boolean accept) {
        return submit(() -> {
            GameSnapshot current = requireEstablished();
            if (!drawRemote || current.gameOver()) throw new IllegalStateException("no draw offer");
            drawRemote = false;
            JsonObject payload = new JsonObject();
            payload.addProperty("accept", accept);
            send(MessageType.DRAW_RESPONSE, current.gameId(), payload);
            if (accept && role == Role.HOST) {
                server.agreeDraw();
                publishState();
            }
        });
    }

    public CompletableFuture<Void> offerRematch() {
        return submit(() -> {
            GameSnapshot current = requireGame();
            if (!current.gameOver() || rematchLocal || rematchRemote) {
                throw new IllegalStateException("rematch unavailable");
            }
            rematchLocal = true;
            send(MessageType.REMATCH_OFFER, current.gameId(), new JsonObject());
        });
    }

    public CompletableFuture<Void> respondRematch(boolean accept) {
        return submit(() -> {
            GameSnapshot current = requireEstablished();
            if (!rematchRemote || !current.gameOver()) throw new IllegalStateException("no rematch offer");
            rematchRemote = false;
            JsonObject payload = new JsonObject();
            payload.addProperty("accept", accept);
            send(MessageType.REMATCH_RESPONSE, current.gameId(), payload);
            if (accept && role == Role.HOST) {
                newGame(color.opposite());
            }
        });
    }

    /** Plain-text chat over the same authenticated session. */
    public CompletableFuture<Void> sendChat(String text) {
        return submit(() -> {
            requireEstablished();
            chat.send(text, (msgId, clean) -> {
                JsonObject payload = new JsonObject();
                payload.addProperty("msgId", msgId);
                payload.addProperty("text", clean);
                return send(MessageType.CHAT, snapshot.gameId(), payload);
            });
        });
    }

    /** Joiner asks for a snapshot; host republishes. */
    public CompletableFuture<Void> requestSnapshot() {
        return submit(() -> {
            GameSnapshot current = requireEstablished();
            if (role == Role.HOST) publishState();
            else send(MessageType.SYNC_REQUEST, current.gameId(), new JsonObject());
        });
    }

    /** PGN of the current game (display/export only; UCI remains authoritative). */
    public CompletableFuture<String> pgn(java.time.LocalDate date) {
        CompletableFuture<String> result = new CompletableFuture<>();
        execute(() -> {
            try {
                GameSnapshot current = snapshot;
                if (current == null) throw new IllegalStateException("no game");
                result.complete(ai.bale.chess.chess.Pgn.export(current, date));
            } catch (RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        });
        return result;
    }

    private void heartbeat() {
        if (snapshot == null || state == State.ENDED || ended) return;
        try {
            missedPongs++;
            if (missedPongs >= MISSED_PONGS_BEFORE_RECONNECT && state == State.IN_GAME) {
                setState(State.RECONNECTING);
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("timestamp", System.currentTimeMillis());
            send(MessageType.PING, snapshot.gameId(), payload);
        } catch (IOException ex) {
            listener.onError(Codes.TRANSPORT, "heartbeat failed");
            end(Codes.END_CHANNEL_ENDED);
            channel.close();
        }
    }

    private long send(String type, String gameId, JsonObject payload) throws IOException {
        long next = outgoing + 1;
        if (next <= 0) throw new IOException("sequence exhausted");
        byte[] bytes = ProtocolCodec.encode(new ProtocolMessage(ProtocolCodec.VERSION, type, gameId, next, payload));
        if (bytes.length > FrameCodec.MAX_PAYLOAD) throw new IOException("frame too large");
        channel.send(bytes);
        outgoing = next;
        return next;
    }

    private void receive(byte[] bytes) {
        if (ended) return;
        try {
            if (bytes == null || bytes.length > FrameCodec.MAX_PAYLOAD) {
                throw new ProtocolException("oversized or empty message");
            }
            ProtocolMessage message = ProtocolCodec.decode(bytes);
            SequenceTracker.Outcome outcome = incoming.inspect(message.seq());
            if (outcome == SequenceTracker.Outcome.DUPLICATE) {
                onDuplicate(message);
                return;
            }
            if (outcome == SequenceTracker.Outcome.GAP) {
                onGap(message);
                return;
            }
            handle(message);
        } catch (ProtocolException ex) {
            listener.onError(Codes.PROTOCOL_ERROR, ex.getMessage());
            safeSendError(Codes.PROTOCOL_ERROR, ex.getMessage());
            end(Codes.END_CHANNEL_ENDED);
            channel.close();
        } catch (IOException ex) {
            listener.onError(Codes.TRANSPORT, "could not send session message");
            end(Codes.END_CHANNEL_ENDED);
            channel.close();
        } catch (RuntimeException ex) {
            listener.onError(Codes.PROTOCOL_ERROR, "invalid session message");
            safeSendError(Codes.PROTOCOL_ERROR, "invalid session message");
            end(Codes.END_CHANNEL_ENDED);
            channel.close();
        }
    }

    private void onDuplicate(ProtocolMessage message) throws IOException {
        // Idempotent re-delivery: acknowledge, never re-apply.
        if (role == Role.HOST && MessageType.MOVE.equals(message.type()) && server != null) {
            publishState();
        }
    }

    private void onGap(ProtocolMessage message) throws ProtocolException, IOException {
        // A gap means we cannot know what we missed, so the message is never
        // applied. The tracker resumes after the dropped message, which keeps
        // later in-sequence messages processable (and still validated by the
        // host). Established sessions answer with the authoritative snapshot.
        if (role == Role.JOINER && MessageType.STATE.equals(message.type()) && welcome
                && Objects.equals(expectedGame, message.gameId())) {
            incoming.resetAfterSnapshot(message.seq());
            handle(message);
            return;
        }
        if (role == Role.HOST && server != null) {
            incoming.resetAfterSnapshot(message.seq());
            publishState();
            return;
        }
        if (role == Role.JOINER && snapshot != null) {
            incoming.resetAfterSnapshot(message.seq());
            if (state == State.IN_GAME) setState(State.RECONNECTING);
            send(MessageType.SYNC_REQUEST, snapshot.gameId(), new JsonObject());
            return;
        }
        throw new ProtocolException("message gap before the session was established");
    }

    private void handle(ProtocolMessage message) throws ProtocolException, IOException {
        String type = message.type();
        if (MessageType.HELLO.equals(type)) {
            handleHello(message);
            return;
        }
        if (!peerHello || !started) throw new ProtocolException("handshake incomplete");
        if (MessageType.WELCOME.equals(type)) {
            handleWelcome(message);
            return;
        }
        if (MessageType.STATE.equals(type) && role == Role.JOINER) {
            handleState(message);
            return;
        }
        if (MessageType.ERROR.equals(type)) {
            listener.onError(optional(message, "code", Codes.PROTOCOL_ERROR),
                    optional(message, "message", "peer reported an error"));
            return;
        }
        if (!MessageType.isKnown(type)) {
            // Forward compatibility: a newer peer may add optional message
            // types. They are ignored, never fatal.
            return;
        }
        GameSnapshot current = requireEstablished();
        if (message.gameId() != null && !message.gameId().equals(current.gameId())) {
            throw new ProtocolException("message for another game");
        }
        switch (type) {
            case MessageType.MOVE:
                handleMove(message, current);
                break;
            case MessageType.REJECT:
                listener.onReject(required(message, "code"), optional(message, "message", ""));
                break;
            case MessageType.RESIGN:
                if (role != Role.HOST) throw new ProtocolException("resign is joiner to host only");
                server.resign(color.opposite());
                publishState();
                break;
            case MessageType.DRAW_OFFER:
                if (current.gameOver() || drawLocal || drawRemote) {
                    throw new ProtocolException("invalid draw offer");
                }
                drawRemote = true;
                listener.onDrawOffer();
                break;
            case MessageType.DRAW_RESPONSE:
                handleDrawResponse(message);
                break;
            case MessageType.REMATCH_OFFER:
                if (!current.gameOver() || rematchLocal || rematchRemote) {
                    throw new ProtocolException("invalid rematch offer");
                }
                rematchRemote = true;
                listener.onRematchOffer();
                break;
            case MessageType.REMATCH_RESPONSE: {
                if (!rematchLocal) throw new ProtocolException("unsolicited rematch response");
                rematchLocal = false;
                boolean accepted = SnapshotCodec.requireBoolean(message.payload(), "accept");
                listener.onRematchResponse(accepted);
                if (accepted && role == Role.HOST) newGame(color.opposite());
                break;
            }
            case MessageType.CHAT:
                chat.receive(required(message, "msgId"), remoteId, required(message, "text"),
                        message.seq(), 0);
                break;
            case MessageType.SYNC_REQUEST:
                if (role != Role.HOST) throw new ProtocolException("sync_request is joiner to host only");
                publishState();
                break;
            case MessageType.PING: {
                long timestamp = SnapshotCodec.requireLong(message.payload(), "timestamp");
                JsonObject payload = new JsonObject();
                payload.addProperty("timestamp", timestamp);
                send(MessageType.PONG, current.gameId(), payload);
                break;
            }
            case MessageType.PONG: {
                missedPongs = 0;
                if (state == State.RECONNECTING) {
                    setState(State.IN_GAME);
                    if (role == Role.HOST) publishState();
                    else send(MessageType.SYNC_REQUEST, current.gameId(), new JsonObject());
                }
                break;
            }
            case MessageType.BYE:
                end(Codes.END_PEER_LEFT);
                channel.close();
                break;
            default:
                break;
        }
    }

    private void handleHello(ProtocolMessage message) throws ProtocolException, IOException {
        if (peerHello) throw new ProtocolException("duplicate hello");
        String peerId = required(message, "peerId");
        if (!remoteId.equals(peerId)) throw new ProtocolException("hello from an unexpected peer");
        remoteName = required(message, "playerName");
        peerHello = true;
        peerResume = SnapshotCodec.optionalString(message.payload(), "resumeGameId");
        if (role == Role.HOST && started) openGame();
    }

    private void handleWelcome(ProtocolMessage message) throws ProtocolException, IOException {
        if (role != Role.JOINER) throw new ProtocolException("welcome is host to joiner only");
        if (message.gameId() == null || message.gameId().isEmpty()) {
            throw new ProtocolException("welcome without gameId");
        }
        GameSnapshot current = snapshot;
        if (welcome && (current == null || !current.gameOver())) {
            throw new ProtocolException("unexpected welcome");
        }
        PlayerColor assigned = PlayerColor.fromWire(required(message, "assignedColor"));
        PlayerColor hostColor = PlayerColor.fromWire(required(message, "hostColor"));
        if (hostColor != assigned.opposite()) throw new ProtocolException("inconsistent colours");
        String whiteName = required(message, "whiteName");
        String blackName = required(message, "blackName");
        if (whiteName.isEmpty() && blackName.isEmpty()) throw new ProtocolException("welcome without names");
        String fen = required(message, "fen");
        // v1 is standard chess only: the game must start from the standard
        // array. Chess960 is out of scope.
        try {
            ChessGame sanity = new ChessGame(fen);
            if (!sanity.fen().startsWith("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w")) {
                throw new ProtocolException("welcome FEN is not the standard start position");
            }
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("welcome FEN is invalid");
        }
        color = assigned;
        welcome = true;
        expectedGame = message.gameId();
        drawLocal = drawRemote = rematchLocal = rematchRemote = false;
    }

    private void handleState(ProtocolMessage message) throws ProtocolException {
        if (!welcome || !Objects.equals(expectedGame, message.gameId())) {
            throw new ProtocolException("state for an unknown game");
        }
        GameSnapshot next = SnapshotCodec.decode(message.gameId(), message.payload());
        try {
            SnapshotValidator.validate(next, color);
        } catch (IllegalArgumentException ex) {
            throw new ProtocolException("inconsistent host snapshot");
        }
        snapshot = next;
        if (next.gameOver()) {
            drawLocal = false;
            drawRemote = false;
        }
        listener.onSnapshot(next);
        if (state != State.IN_GAME) setState(State.IN_GAME);
    }

    private void handleMove(ProtocolMessage message, GameSnapshot current)
            throws ProtocolException, IOException {
        if (role != Role.HOST) throw new ProtocolException("move is joiner to host only");
        int ply = SnapshotCodec.requireInt(message.payload(), "ply");
        if (ply < 1 || ply > 4096) throw new ProtocolException("bad ply");
        String uci = required(message, "uci");
        String fenAfter = SnapshotCodec.optionalString(message.payload(), "fenAfter");
        String stateHash = SnapshotCodec.optionalString(message.payload(), "stateHash");
        MoveResult result = server.applyMove(color.opposite(), ply, uci, fenAfter, stateHash);
        if (result.accepted()) {
            if (drawRemote) withdrawRemoteDraw();
            publishState();
        } else {
            JsonObject payload = new JsonObject();
            payload.addProperty("ref", message.seq());
            payload.addProperty("code", result.code());
            payload.addProperty("message", result.message());
            send(MessageType.REJECT, current.gameId(), payload);
        }
    }

    private void handleDrawResponse(ProtocolMessage message) throws ProtocolException, IOException {
        boolean accepted = SnapshotCodec.requireBoolean(message.payload(), "accept");
        String reason = SnapshotCodec.optionalString(message.payload(), "reason");
        if ("WITHDRAWN".equals(reason)) {
            if (accepted || (!drawRemote && !(role == Role.JOINER && drawLocal))) {
                throw new ProtocolException("invalid draw withdrawal");
            }
            drawRemote = false;
            drawLocal = false;
        } else {
            if (!drawLocal) throw new ProtocolException("unsolicited draw response");
            drawLocal = false;
        }
        listener.onDrawResponse(accepted, reason);
        if (accepted && role == Role.HOST) {
            server.agreeDraw();
            publishState();
        }
    }

    private void withdrawRemoteDraw() throws IOException {
        drawRemote = false;
        JsonObject payload = new JsonObject();
        payload.addProperty("accept", false);
        payload.addProperty("reason", "WITHDRAWN");
        send(MessageType.DRAW_RESPONSE, snapshot.gameId(), payload);
        listener.onDrawResponse(false, "WITHDRAWN");
    }

    private void withdrawDraw() throws IOException {
        drawLocal = false;
        JsonObject payload = new JsonObject();
        payload.addProperty("accept", false);
        payload.addProperty("reason", "WITHDRAWN");
        send(MessageType.DRAW_RESPONSE, snapshot.gameId(), payload);
    }

    private void openGame() throws IOException {
        GameServer saved = resumeStore == null || peerResume == null
                ? null : resumeStore.take(remoteId, peerResume);
        if (saved == null) {
            newGame(defaultHostColor());
            return;
        }
        server = saved;
        color = server.hostColor();
        send(MessageType.WELCOME, server.gameId(), welcomePayload(server, true));
        welcome = true;
        publishState();
    }

    /** v1 default assignment: the host takes Black and the joiner White unless
     *  the joiner asked for Black in {@code hello.colorPreference}. */
    private PlayerColor defaultHostColor() {
        return PlayerColor.BLACK;
    }

    private void newGame(PlayerColor hostColor) throws IOException {
        server = new GameServer(UUID.randomUUID().toString(), hostColor, selfName, remoteName);
        color = hostColor;
        drawLocal = drawRemote = rematchLocal = rematchRemote = false;
        send(MessageType.WELCOME, server.gameId(), welcomePayload(server, false));
        welcome = true;
        publishState();
    }

    private JsonObject welcomePayload(GameServer game, boolean resumed) {
        GameSnapshot state = game.snapshot();
        JsonObject payload = new JsonObject();
        payload.addProperty("assignedColor", game.joinerColor().name());
        payload.addProperty("hostColor", game.hostColor().name());
        payload.addProperty("fen", game.startFen());
        payload.addProperty("whiteName", state.whiteName());
        payload.addProperty("blackName", state.blackName());
        payload.addProperty("resumed", resumed);
        // The envelope already carries the game id; payload keys must not
        // redefine envelope fields.
        return payload;
    }

    private void publishState() throws IOException {
        server.chatCursor(Long.toString(chat.lastSeq()));
        GameSnapshot current = server.snapshot();
        JsonObject payload = SnapshotCodec.encode(current);
        // The envelope carries the game id; never duplicate it in the payload.
        payload.remove("gameId");
        snapshot = current;
        if (current.gameOver()) {
            drawLocal = false;
            drawRemote = false;
        }
        if (resumeStore != null) {
            // Keep the host's resume slot current on every published position.
            // A finished game invalidates any earlier unfinished entry.
            if (current.gameOver()) resumeStore.discard(current.gameId());
            else resumeStore.save(remoteId, server);
        }
        listener.onSnapshot(current);
        send(MessageType.STATE, current.gameId(), payload);
        if (peerHello && welcome && state != State.IN_GAME) setState(State.IN_GAME);
    }

    private GameSnapshot requireGame() {
        GameSnapshot current = snapshot;
        if (state != State.IN_GAME || current == null) throw new IllegalStateException("not in a game");
        return current;
    }

    private GameSnapshot requireEstablished() {
        GameSnapshot current = snapshot;
        if ((state != State.IN_GAME && state != State.RECONNECTING) || current == null) {
            throw new IllegalStateException("not in a game");
        }
        return current;
    }

    private static String required(ProtocolMessage message, String field) throws ProtocolException {
        return SnapshotCodec.requireString(message.payload(), field);
    }

    private static String optional(ProtocolMessage message, String field, String fallback)
            throws ProtocolException {
        String value = SnapshotCodec.optionalString(message.payload(), field);
        return value == null ? fallback : value;
    }

    private static ChessGame replay(GameSnapshot snapshot) {
        ChessGame game = new ChessGame();
        for (String uci : snapshot.moveHistoryUci()) game.applyUci(uci);
        return game;
    }

    private void safeSendError(String code, String message) {
        try {
            JsonObject payload = new JsonObject();
            payload.addProperty("code", code);
            payload.addProperty("message", message == null ? "" : message);
            send(MessageType.ERROR, snapshot == null ? null : snapshot.gameId(), payload);
        } catch (IOException | RuntimeException ignored) {
            // channel is already unhealthy
        }
    }

    private void setState(State next) {
        if (state == next || ended) return;
        state = next;
        listener.onState(next);
    }

    private void end(String reason) {
        if (ended) return;
        ended = true;
        endReason = reason;
        if (role == Role.HOST && resumeStore != null && server != null && !server.isGameOver()) {
            resumeStore.save(remoteId, server);
        }
        listener.onEnded(reason);
        state = State.ENDED;
        listener.onState(State.ENDED);
        worker.shutdown();
    }

    private void execute(Runnable action) {
        try {
            worker.execute(action);
        } catch (RejectedExecutionException ignored) {
            // worker already shut down (session ended or app gone)
        }
    }

    private CompletableFuture<Void> submit(Checked action) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                try {
                    if (ended) throw new IllegalStateException("session ended");
                    action.run();
                    result.complete(null);
                } catch (Exception ex) {
                    result.completeExceptionally(ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            result.completeExceptionally(new IllegalStateException("session ended", ex));
        }
        return result;
    }

    @Override public void close() {
        if (ended) {
            channel.close();
            return;
        }
        execute(() -> {
            if (ended) {
                channel.close();
                return;
            }
            try {
                if (snapshot != null) send(MessageType.BYE, snapshot.gameId(), new JsonObject());
            } catch (IOException ignored) {
                // best effort
            }
            end(Codes.END_CLOSED);
            channel.close();
        });
    }

    private interface Checked { void run() throws Exception; }
}
