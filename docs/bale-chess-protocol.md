# Bale Chess wire protocol (v1)

The chess protocol runs **inside an existing Bale call**, on a reliable ordered
byte stream that both peers open on the call's own QUIC tunnel. It is not the
call's media path, and it is not a WebSocket, a bot API, a modem link or an
external game server.

```
Bale app  ──signaling──▶  Bale servers        (auth, contacts, call setup, media)
   │
   └── call (existing Bale transport, unchanged)
           │
           ├── audio/video (untouched)
           └── app stream ── 4-byte length + UTF-8 JSON ── chess protocol
```

Everything below is implemented in
`bale-chess/src/main/java/ai/bale/chess/protocol/` and
`bale-chess/src/main/java/ai/bale/chess/session/`.

## 1. Transport expectations

* **Reliable, ordered, duplex byte stream.** The production adapter is the
  QUIC bi-directional stream opened by `lktunnel`'s `open_app_stream` on both
  sides of the call; the app reaches it through `lktunnel-jni`
  (`NativeAppStream` → `ByteStream`).
* No raw `'I'` (interleaved) frames, no TUN, NAT, SOCKS5 or IP forwarding.
* Out-of-order/unreliable carriers are not supported by v1: the framing assumes
  an ordered stream.

## 2. Framing

```
+--------------------+-------------------------------+
| 4-byte BE length N | N bytes: UTF-8 JSON envelope  |
+--------------------+-------------------------------+
```

* `N` is the JSON payload length only; `1 <= N <= 65536` (64 KiB).
* `N == 0`, `N > 65536`, or a negative length is a framing violation: the
  channel reports `onProtocolError` and closes.
* The decoder is a streaming decoder: it tolerates **partial reads** (a frame
  split over any number of reads) and **coalesced frames** (several frames in
  one read). `FramedChannel` accumulates until the header and body are complete.
* Sending is serialized per channel; a write either fully succeeds or throws.
* The Rust side moves raw bytes only (chunks up to 8 KiB); all framing lives in
  `FrameCodec`/`FramedChannel`.

## 3. Envelope

Every message is one JSON object with exactly these top-level members:

| field | type | meaning |
|-------|------|---------|
| `v` | integer | protocol version, must be `1` |
| `type` | string | message type (see below), 1–32 chars |
| `gameId` | string or absent | the authoritative game id, when a game exists |
| `seq` | integer ≥ 1 | per-sender monotonic sequence number |
| `payload` | object or absent | type-specific fields |

Rules:

* Unknown **envelope** versions (`v` ≠ 1, non-integer `v`) are rejected with
  `UNSUPPORTED_VERSION`; the session ends.
* Unknown **message types** are ignored (forward compatibility), never fatal.
* A payload may not redefine `v`, `type`, `gameId` or `seq`
  (`ProtocolCodec.encode` refuses, `decode` rejects).
* Unknown *payload* fields are ignored.
* UTF-8 only. Invalid JSON, trailing data after the object, arrays at the top
  level, or missing `seq` end the session with `PROTOCOL_ERROR`.

## 4. Message types

### 4.1 Session / game setup

| type | direction | payload |
|------|-----------|---------|
| `hello` | joiner → host | `peerId`, `playerName`, `resumeGameId?`, `capabilities?` |
| `welcome` | host → joiner | `assignedColor` (`WHITE`/`BLACK`), `hostColor`, `fen` (start position), `whiteName`, `blackName`, `resumed` |
| `state` | host → joiner | full snapshot payload (see 4.3) |
| `sync_request` | joiner → host | empty; host answers with `state` |
| `ping` / `pong` | either | empty; heartbeat, 10 s interval, 3 missed pongs → `RECONNECTING` |

`hello.resumeGameId` asks the host to continue an unfinished game it still
holds (see §7). `capabilities` is informational only in v1.

The first `hello` carries `seq = 1`. `welcome` and the initial `state` come from
the host's own sequence (1, 2, …).

### 4.2 Moves

| type | direction | payload |
|------|-----------|---------|
| `move` | joiner → host (and host → itself) | `ply` (expected ply, 1-based), `uci`, `fenAfter?`, `stateHash?` |
| `reject` | host → joiner | `ref` (seq being rejected), `code`, `message` |

The host validates **every** move through the chess library with full legality
(`doMove(move, true)`), checks whose turn it is and that `ply == current ply + 1`,
and only then commits. `fenAfter`/`stateHash` are cross-checks; a disagreement
is a `HASH_MISMATCH` rejection, never a position change. Rejections never move
the game.

Reject codes: `ILLEGAL_MOVE`, `OUT_OF_ORDER`, `GAME_OVER`, `UNAUTHORIZED`,
`HASH_MISMATCH`, `BAD_PROMOTION`.

### 4.3 State snapshot (`state`)

| field | type | notes |
|-------|------|-------|
| `fen` | string | authoritative position |
| `ply` | integer | 0-based count of half-moves |
| `lastMoveUci` | string? | absent on ply 0 |
| `turn` | `WHITE`/`BLACK` | side to move |
| `inCheck` | boolean | |
| `gameOver` | boolean | |
| `winner` | `WHITE`/`BLACK`/`DRAW`/`NONE` | |
| `reason` | string? | `CHECKMATE`, `STALEMATE`, `THREEFOLD_REPETITION`, `FIFTY_MOVE_RULE`, `INSUFFICIENT_MATERIAL`, `DRAW_AGREEMENT`, `RESIGNATION`, `ABANDONED` |
| `moveHistoryUci` | array of string | length must equal `ply` |
| `stateHash` | string | hash of the committed position |
| `chatCursor` | string | host's last chat sequence |
| `hostColor` | `WHITE`/`BLACK` | colour of the call acceptor |
| `whiteName`, `blackName` | string | roster names |

A standalone snapshot payload may also carry `gameId`; the codec binds it to
the envelope and rejects a mismatch. Inside a `state` message the envelope owns
the id, so the payload omits it (`SnapshotCodec.encodeForEnvelope`).

The joiner validates every snapshot (`SnapshotValidator`): game id, FEN
legality, `ply == history.length`, turn/check consistency, state hash. A
snapshot that fails validation ends the session; an invalid move from the host
can never be "forced" onto the local board.

### 4.4 Resign / draw / rematch

| type | direction | payload |
|------|-----------|---------|
| `resign` | joiner → host | empty (host applies it) |
| `draw_offer` | either | empty |
| `draw_response` | either | `accept` (bool), `reason?` |
| `rematch_offer` | either | empty (only when the game is over) |
| `rematch_response` | either | `accept` (bool) |

Draw rules:

* Only one outstanding offer at a time; offering while one is open is refused
  locally.
* **Withdrawal:** playing a move while your own offer is outstanding, or while a
  remote offer is open, withdraws it by sending
  `draw_response {accept:false, reason:"WITHDRAWN"}`. Withdrawals are validated;
  an unsolicited withdrawal is a protocol error.
* `accept: true` makes the host finish the game with `DRAW_AGREEMENT`.

Rematch rules:

* Only offered/answered after `gameOver`.
* Accepted rematch **keeps the call**, swaps colours, and starts a new game with
  a fresh `gameId`: the host sends a new `welcome` (allowed once the previous
  snapshot was `gameOver`) followed by the new `state` (ply 0).

### 4.5 Chat

| type | direction | payload |
|------|-----------|---------|
| `chat` | either | `msgId`, `text` |

* 1–500 Unicode **code points** after sanitization (control characters stripped,
  whitespace collapsed); empty or oversize is refused locally.
* Rate limit: ~1 message/second, burst 5 (`RATE_LIMITED`).
* History: the last 200 messages are kept in memory for the session.
* `state.chatCursor` lets the host tell the joiner how much chat it has.
* Ordering: each sender's messages keep their own `seq`; interleaving between
  the two senders follows arrival order.

### 4.6 Teardown / errors

| type | direction | payload |
|------|-----------|---------|
| `bye` | either | `reason?` |
| `error` | either | `code`, `message` |

`error` is informational for recoverable protocol problems; a protocol
violation ends the session with `PROTOCOL_ERROR` and closes the channel.

## 5. Sequencing

* Each peer numbers its own outgoing messages `1, 2, 3, …`.
* The receiver tracks the expected next sequence.
* **Duplicate** (`seq <= lastSeen`): the message is *never* re-applied. The host
  answers with its authoritative `state`, so a redelivered move cannot happen
  twice.
* **Gap** (`seq > expected`): the message is *not trusted* and never applied.
  The tracker resumes after the dropped message, and:
  * the host replies with `state`;
  * the joiner, when the gap is a `state`, adopts it (self-contained snapshot);
    otherwise it sends `sync_request` and shows `RECONNECTING`.
* A gap before the session is established is a protocol error.

## 6. Call/flight state machine (`ChessSession`)

```
IDLE ──invite()──▶ INVITING ──call connected──▶ CONNECTING ──hello/welcome/state──▶ IN_GAME
  ▲                   │                             │                                  │
  │                   └──cancel / timeout / reject──┴───────────error──────────────────┤
  │                                                                                   ▼
  └──────────────────────────── ENDED ◀── hangUp / call dropped / bye ◀──── RECONNECTING
```

* Ringing timeout 45 s, invite rate limit 5 s.
* An incoming Bale call is only surfaced as an invitation when the core
  classifies the caller as an eligible `USER` contact; otherwise the admission
  decision is `REJECT` (busy, unknown, not a player) or `SILENTLY_IGNORE`.
* Exactly one authoritative game per match, hosted by the call acceptor.
  Rematch keeps the call but starts a new game.

## 7. Reconnect and resume

* A dropped call ends the match session (`CHANNEL_ENDED`) — the game itself
  survives on the host in `ResumeStore` (10-minute window).
* The host refreshes the stored position on **every** published state and
  discards it when the game finishes.
* Re-inviting the same peer sends `hello.resumeGameId = <previous gameId>`.
  * Still stored and unfinished → the host resumes the same `gameId`, `ply` and
    colours (`welcome.resumed = true`).
  * Expired (default 10 min) or finished → a fresh game with a new `gameId` and
    ply 0.
* The store is keyed by the peer id authenticated by the call layer, never by a
  wire-asserted id.

## 8. Versioning

`v` is `1`. Adding optional messages or optional payload fields is backward
compatible (unknown types/fields are ignored). Changing framing, envelope
meaning, or the meaning of an existing field requires `v = 2`; v1 peers reject
unknown versions with `UNSUPPORTED_VERSION` instead of guessing.

## 9. Examples

Hello (joiner, seq 1):

```json
{"v":1,"type":"hello","seq":1,"payload":{"peerId":"12345","playerName":"Alice","capabilities":["chat","resume"]}}
```

Welcome (host):

```json
{"v":1,"type":"welcome","gameId":"6f0c…","seq":2,"payload":{"assignedColor":"WHITE","hostColor":"BLACK","fen":"rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1","whiteName":"Alice","blackName":"Bob","resumed":false}}
```

Move (joiner):

```json
{"v":1,"type":"move","gameId":"6f0c…","seq":2,"payload":{"ply":1,"uci":"e2e4","fenAfter":"rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1","stateHash":"…"}}
```

State (host):

```json
{"v":1,"type":"state","gameId":"6f0c…","seq":3,"payload":{"fen":"…","ply":1,"lastMoveUci":"e2e4","turn":"BLACK","inCheck":false,"gameOver":false,"winner":"NONE","moveHistoryUci":["e2e4"],"stateHash":"…","chatCursor":"0","hostColor":"BLACK","whiteName":"Alice","blackName":"Bob"}}
```

Draw withdrawal:

```json
{"v":1,"type":"draw_response","gameId":"6f0c…","seq":7,"payload":{"accept":false,"reason":"WITHDRAWN"}}
```
