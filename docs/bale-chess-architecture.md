# Bale Chess architecture

Bale Chess is two modules plus the changes they need from the existing BaleVPN
codebase:

| module | what it is | platforms |
|--------|-----------|-----------|
| `bale-chess/` | headless, pure-Java core: rules, protocol, sessions, contacts, chat, resume | plain JVM (Java 17 source level, Java 11 compatible), zero Android imports |
| `bale-chess-app/` | Android application (Java UI on top of the core) | Android 7.0+ (API 24), Java 11 |
| `lktunnel-rust/lktunnel` + `bale-vpn-android/rust/lktunnel-jni` | the existing reliable QUIC "app stream" and a small set of additive JNI exports | Rust / JNI |

The chess feature does **not** re-implement chess, and does not re-implement
Bale. Legality, draw detection, SAN and PGN data come from
`com.github.bhlangonijr:chesslib:1.3.7`. Authentication, contacts, call setup and
media come from the existing BaleVPN stack.

## 1. Why a call, and what rides on it

Two players must already be able to call each other in Bale. The **call acceptor
(host) is the authority**: it owns the game, validates every move and publishes
state. The **caller (joiner)** is a client that renders what the host says.

Inside the call, both sides open one bi-directional **application stream** on the
QUIC tunnel that `lktunnel` already establishes for the call. That stream carries
only the chess protocol (length-prefixed JSON). Audio/video, signaling, TUN,
NAT, SOCKS5 and WebRTC are untouched — the chess app never enables any of them.

```
┌─────────────────────────── Android device A (host) ────────────────────────────┐
│ ChessActivity ──▶ AppContainer ──▶ ChessSession ──▶ MatchSession(HOST)         │
│                        │                  │              │                    │
│                        │                  │              └─ GameServer ──▶ chesslib
│                        │                  └─ CallPort ──▶ NativeCallPort       │
│                        │                                     │  (JNI)          │
│                        └─ ContactsService ◀── NativeContactSource ── Bale users RPC
│                                                              │                 │
│                                       NativeAppStream ◀─ app stream (QUIC)     │
└────────────────────────────────────────────────────────────────────────────────┘
```

## 2. Core packages (`bale-chess/src/main/java/ai/bale/chess`)

| package | responsibility |
|---------|----------------|
| `chess/` | `ChessGame` (thin wrapper over chesslib: FEN load/copy, legal moves, UCI validation, SAN, status), `GameServer` (authoritative per-match game: turn checks, ply checks, hash checks, forced draw/resign), `Pgn` (export) |
| `model/` | `GameSnapshot`, `PlayerColor`, `Winner`, `ResultReason` — the immutable state that crosses the wire and the UI |
| `protocol/` | `FrameCodec` (4-byte BE framing), `ProtocolCodec` (envelope), `ProtocolMessage`, `MessageType`, `Codes`, `SnapshotCodec` (strict explicit JSON mapping), `SequenceTracker`, `ChatCodec` |
| `transport/` | ports and in-memory implementations: `ByteStream`, `FramedChannel`, `ReliableChannel`, `LoopbackByteStream`, `LoopbackChannel` |
| `session/` | `ChessSession` (call/invitation flight), `MatchSession` (handshake, moves, state, draw/rematch, heartbeat), `SnapshotValidator`, `IncomingInvitation`, `ResumeStore`, `AuthPort`, `AuthUser`, `CallPort` |
| `contacts/` | `ContactsService` + `ContactSource`: classification of contacts into invitable players vs everything else |
| `chat/` | `ChatService`: sanitization, rate limit, 200-message history |
| `loopback/` | two-instance harness used by tests and the demo task |

### Authority & validation

* One `GameServer` per match, on the host only.
* `GameServer.applyMove(actor, expectedPly, uci, claimedFen, claimedHash)`:
  1. rejects when the game is over,
  2. rejects `ply != currentPly + 1`,
  3. rejects an actor that is not the side to move,
  4. validates with chesslib (`doMove(…, true)`) on a *copy*, and only then
     commits,
  5. compares the claimed FEN/hash and rejects `HASH_MISMATCH` instead of
     accepting a divergent position.
* The joiner validates every host snapshot (`SnapshotValidator`): envelope game
  id, FEN legality, `ply` vs history length, turn/check consistency, state hash.
  An invalid snapshot ends the session; the local board is never forced.
* Rematch: colours swap, a new game id is generated, the call stays up.

### Contacts and eligibility

Contacts are a core responsibility, not UI logic. `ContactsService` consumes
`ContactSource.RawContact`s and produces `Contact` rows:

* Only `USER + CALLABLE` with a durable identity becomes an `InviteCandidate`.
* Groups, channels, bots, blocked entities, entities without a stable identity
  and entities with unknown callability are still listed (greyed) with a
  machine-readable reason: `GROUP_NOT_PLAYER`, `CHANNEL_NOT_PLAYER`,
  `BOT_NOT_SUPPORTED`, `BLOCKED`, `MISSING_STABLE_IDENTITY`,
  `CALLABILITY_UNKNOWN`, `UNKNOWN_ENTITY`.
* The authenticated user is filtered out.
* Duplicate metadata is merged conservatively: a non-user record wins, so a
  group can never become invitable because another page repeated it as a user.
* **Nothing is inferred from a display name.** Callability comes from the wire
  (private-peer identity material).
* Infinite scroll is core pagination (`refresh()` / `loadMore()` /
  `isExhausted()` / cursor), with duplicate-cursor protection.

## 3. Sessions

`ChessSession` owns the call lifecycle for the app: `invite`, incoming
admission, ring timeout (45 s), invite rate limit (5 s), transitions to
`CONNECTING`, creation of `MatchSession` when the app stream is up, and
teardown. It is deliberately transport-agnostic: it only knows `CallPort`
(place/discard call, admission, connected-with-channel events) and `AuthPort`.

`MatchSession` owns the protocol session: hello/welcome handshake, move
validation and forwarding, authoritative state publication, reject handling,
draw/rematch, chat, heartbeat (`ping`/`pong`), sequence tracking and resume.
All its callbacks are delivered on a single worker thread, so callers do not need
their own synchronization.

`MatchSession` never trusts the transport on its own: the same code path is used
for the loopback channel and for the QUIC app stream.

## 4. Android layers (`bale-chess-app`)

| layer | file | notes |
|-------|------|-------|
| JNI call adapter | `NativeCallPort.java` | maps `CallPort` onto the existing `ClientTunnelManager`/`ServerTunnelManager` (`LkManagerNative`), wraps the connected tunnel's app stream in `FramedChannel`, and maps admission decisions back to accept/reject/ignore |
| JNI byte stream | `NativeAppStream.java` | `ByteStream` over `lktunnel-jni` `open_app_stream`/`send`/`recv`/`close`; buffers partial chunks |
| JNI contacts | `NativeContactSource.java` | `ContactSource` over the new `nativeListContactEntries` export (decoded user metadata, access-hash-backed callability) |
| application graph | `AppContainer.java` | owns auth, signaling handle, `ContactsService`, `NativeCallPort`, `ChessSession`, `ResumeStore`; forwards core callbacks to the UI on the main thread |
| UI presenters | `ui/GamePresenter.java`, `ui/ContactsPresenter.java` | pure Java, no Android imports, unit-tested on the JVM; selection, legal-target computation, explicit promotion picker, status/chat/contacts rendering decisions |
| board | `ChessBoardView.java` | renders FEN, selection, legal targets, last move; reports square taps only |
| screens/lifecycle | `ChessActivity.java` | sign-in, contacts, game screen; rotation-safe because the session lives in the `Application` container |
| background | `ChessCallService.java` | foreground service (generic, content-free notification) while a call is live |

### Lifecycle and "ViewModel" role

AndroidX `ViewModel` is deliberately **not** used. Its job — keeping call/game
state alive across activity recreation — is done by the process-scoped
`AppContainer` on `Application`, which is strictly stronger: it survives
rotation *and* activity replacement, and it also owns the foreground service
lifetime. The per-screen state that a ViewModel would normally hold (selection,
promotion picker, chat list, contacts query) lives in the two presenters, which
are plain Java classes re-created from the container's current match/snapshot on
attach. Fragments and Navigation are not used: one activity, three screens.

The UI never computes legality or eligibility itself: the presenters ask the
core (`ChessGame.legalMovesUci`, `ContactsService.allContacts`), and the host
remains the only authority.

## 5. Changes to the existing BaleVPN code (additive only)

* `lktunnel` (`app_stream.rs`): the app stream now carries **raw ordered bytes**
  instead of its own length-prefixed frames, with a documented 8 KiB chunk size.
  Framing moved up to the chess core, so the two peers see one consistent
  protocol and the Rust layer stays framing-agnostic. Existing tests were
  rewritten for the new (simpler) contract; no other VPN behaviour changed.
* `bale-signaling`: added `BaleSignaling::list_contact_entries(…)` returning
  peer + display name + decoded kind + callability, using the same cached
  contact list as `list_contacts`. Existing trait and API untouched.
* `lktunnel-jni`: added `nativeListContactEntries` (with `NativeContactEntry` /
  `NativeContactEntryPage`), and exported the app-stream functions used by the
  chess adapter. `BaleAuthNative` was made public so Java application code can
  call the existing stateless auth RPCs.
* Android build: `bale-vpn-android/settings.gradle.kts` already includes
  `:bale-chess` and `:bale-chess-app`; the chess app reuses the VPN module's
  `cargoBuild` for its `.so`, and can skip it with
  `-Pbale.chess.skipNative=true` for host-only unit tests.

Nothing in the VPN code path reads, writes or gates on chess state.

## 6. Threading

| thread | work |
|--------|------|
| UI thread | view updates only; intents are forwarded to core futures |
| `bale-chess-session` | `ChessSession` state machine (single-threaded executor) |
| `bale-chess-dial` | `CallPort.placeCall` (blocking JNI) |
| `bale-chess-match` | `MatchSession` message processing and publication |
| `bale-chess-framed-reader` | blocking stream reads → frames |
| `bale-chess-app` | container work: connect, whoami, contact fetches |
| tokio (native) | signaling, QUIC/TLS, app stream |

## 7. Security and privacy posture

* One authoritative game per match, host-validated moves, sequence tracking,
  strict snapshot validation, size-capped frames, strict JSON typing.
* No new listening sockets: the app stream lives inside the existing call; the
  chess app binds nothing, and never enables TUN/NAT/SOCKS5.
* No secrets in logs/notifications/commits: tokens live in the existing
  `JavaTokenStore`; the UI shows display names, never phone numbers; the
  foreground notification only says "Chess call in progress".
* SSRF filtering and existing transport hardening are untouched.
* Chat is plain text, length-capped, rate-limited and sanitized; no HTML/BBCode.
