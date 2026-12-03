# Bale Chess — headless core

Online two-player chess played **inside an existing Bale call**.

* The **call acceptor (host)** is the authority: it owns one `GameServer`, checks
  every move with `com.github.bhlangonijr:chesslib:1.3.7` and publishes state.
* The **caller (joiner)** renders the host's snapshots and sends candidate moves.
* The protocol rides the call's own reliable QUIC **application stream** as
  length-prefixed JSON. No bot API, WebSocket relay, modem tones, external chess
  server, TUN, NAT, SOCKS5 or IP forwarding is involved.

This module is plain Java with **no Android imports**. The Android GUI lives in
`bale-chess-app/`.

```
bale-chess/
  src/main/java/ai/bale/chess/
    chess/      ChessGame (chesslib wrapper), GameServer (authority), Pgn
    model/      GameSnapshot, PlayerColor, Winner, ResultReason
    protocol/   framing, envelope, snapshot codec, sequence tracker, codes
    transport/  ByteStream / ReliableChannel ports, FramedChannel, loopback
    session/    ChessSession (calls), MatchSession (game), SnapshotValidator,
                ResumeStore, AuthPort, CallPort, IncomingInvitation
    contacts/   ContactsService (eligibility), ContactSource
    chat/       ChatService (sanitize, rate limit, 200-message history)
    loopback/   two-instance harness + demo
  src/test/java/ai/bale/chess/
    CoreTest, ChessSessionTest, MatchSessionTest, SnapshotValidatorTest,
    ProtocolTest, LoopbackFlowTest, ContactsTest, PgnTest
```

## Rules are delegated, not re-implemented

`ChessGame` is a thin adapter: it loads FENs, copies positions, lists legal
moves, validates UCI moves, produces SAN and exposes chesslib's position status.
`GameServer` enforces *game* invariants (turn, ply, claimed hash) but the chess
rules themselves are always chesslib's `doMove(move, true)`. There is no
hand-rolled legality, check, draw or promotion code anywhere in the repo.

## Contacts are core, not UI

`ContactsService` classifies contacts from wire metadata only:

* invitable = `USER` **and** `CALLABLE` **and** a durable identity;
* groups / channels / bots / blocked / unresolved / missing-identity /
  unknown-callability rows are kept but never offered as invitations;
* the authenticated user is filtered out;
* duplicate records merge conservatively (a non-user record wins);
* reason codes: `GROUP_NOT_PLAYER`, `CHANNEL_NOT_PLAYER`, `BOT_NOT_SUPPORTED`,
  `BLOCKED`, `MISSING_STABLE_IDENTITY`, `CALLABILITY_UNKNOWN`,
  `UNKNOWN_ENTITY`.

No decision in this module looks at a display name.

## Build and test

Requirements: a JDK (CI uses 17; this module compiles with a Java 11 source/target
level), and network access to Maven Central + JitPack for `chesslib` and `gson`.

```bash
# unit + protocol + state-machine + loopback tests
./gradlew :bale-chess:test

# same suite with per-test output
./gradlew :bale-chess:test --info

# two in-process peers playing a scripted game (prints the transcript + PGN)
./gradlew :bale-chess:loopbackDemo
```

The Gradle wrapper lives at the repo root; `settings.gradle.kts` includes only
`:bale-chess`, so this build never touches Android. The Android app is built from
the Android project, which includes both modules:

```bash
cd bale-vpn-android
./gradlew :bale-chess-app:assembleDebug                      # needs NDK + cargo-ndk
./gradlew :bale-chess-app:testDebugUnitTest -Pbale.chess.skipNative=true
```

CI (`.github/workflows/bale-chess.yml`) runs, on every push:

| job | what it proves |
|-----|----------------|
| `core-jvm` | `:bale-chess:test` green on a clean JDK 17 runner (plus `loopbackDemo` transcript upload) |
| `app-unit` | `:bale-chess-app:testDebugUnitTest` — the Android module's pure-Java presenters and the core on the JVM |
| `rust-app-stream` | `cargo test -p lktunnel --lib app_stream` and a host `cargo check` of the JNI shim (Android cross-compilation is covered by the APK job) |
| `android-app` | full `:bale-chess-app:assembleDebug`: Kotlin bridge + Java UI + cross-compiled JNI shim → APK artifact |

`docs/bale-chess-testing.md` splits the evidence into (a) JVM tests,
(b) loopback two-instance + Android fake-core tests, and (c) real two-account
Bale calls — (c) is **NOT RUN** here and the document says exactly how to run it.

## Using the core from an app

```java
ResumeStore resume = new ResumeStore();                 // 10-minute window
ChessSession session = new ChessSession(
        authPort,                                       // who am I / signed in?
        contactsService,                                // ContactsService over your ContactSource
        callPort,                                       // place/discard Bale calls + admission
        resume,
        sessionListener,                                // state, invitations, match ready
        matchListener);                                 // snapshots, rejects, draw/rematch, chat

// outgoing
for (InviteCandidate candidate : contactsService.list("")) { /* only these are invitable */ }
session.invite(candidate);                              // or invite(candidate, lastGameId) to resume

// incoming
session.respondIncoming(true);                          // after showing IncomingInvitation

// once onMatchReady(match):
match.move("e2e4");                                     // host validates; joiner sends
match.offerDraw(); match.respondDraw(true);
match.offerRematch(); match.respondRematch(true);
match.sendChat("good game");
String pgn = match.pgn(LocalDate.now()).get();
```

All core methods return `CompletableFuture`s and callbacks arrive on the core's
worker threads; the Android container re-dispatches them to the main thread.

## Troubleshooting sign-in and contacts

The app distinguishes a *pending* session from an *expired* one; only the latter
logs you out.

| message | meaning | what to do |
|---------|---------|------------|
| `Session expired — sign in again` | Bale rejected the stored token (`onAuthExpired`) | sign in again; the token has been cleared |
| `Bale has not confirmed the session yet — tap Reconnect` | the WebSocket handshake / self record is not ready yet (this is *not* an expiry) | check the network and tap **Reconnect** |
| `Could not connect to Bale — check your connection` | `connect()` failed | check the network and tap **Reconnect** |
| `Contacts unavailable — pull down to retry` | the contacts RPC failed | pull to refresh / tap **Reconnect** |
| `No Bale contacts yet…` | the fetch succeeded but the account has no callable contacts | add contacts in the Bale app, then refresh |

Note that `whoami()` is a *cached* read populated by the handshake's `LoadSelf`
round-trip, so the app polls it for up to 30 s instead of treating the first
empty answer as an expired token.

## Diagnosing a crash

`CrashLog` installs a process-wide `UncaughtExceptionHandler` first thing in
`ChessApplication.onCreate`, chains to the previous handler (so the system
dialog and the Play Store report still work) and writes the trace of an
uncaught exception to `filesDir/last-crash.txt` (8 KB cap, no user content — a
timestamp, the tag of the thread and the stack trace). The next launch shows it
in a dialog with a **Copy** button; the same text is logged under the logcat tag
`BaleChess`.

* If the app dies again, reopen it and press **Copy** in the dialog, or run
  `adb logcat -d -b crash` on the device.
* Nothing in the app may let a `Throwable` escape a Java/Kotlin method that Rust
  invokes through JNI: an exception crossing the boundary from a JNI call made on
  a runtime-attached native thread aborts the process instead of being thrown.
  `NativeCallPort`'s `SessionListener` callbacks, the container's UI dispatch and
  the token-store calls are therefore fully contained, and native-only class
  lookups use the `GlobalRef` cached in `JNI_OnLoad` (`FindClass` cannot resolve
  app classes from a native thread).

## Scope and limitations

* v1 is standard chess only (no Chess960, no variants, no clocks).
* The protocol requires a reliable ordered stream; the call must be connected.
* Resume is in-memory with a 10-minute window: a process death loses the host's
  saved game (the opponent then gets a fresh game instead of a stale one).
* Only Android has a GUI in this repository.
* Real two-account Bale validation is documented but not executed here — see
  `docs/bale-chess-testing.md`.

## Documentation

* [`docs/bale-chess-architecture.md`](../docs/bale-chess-architecture.md) — components, authority, threading, changes to BaleVPN.
* [`docs/bale-chess-protocol.md`](../docs/bale-chess-protocol.md) — framing, envelope, messages, sequencing, resume.
* [`docs/bale-chess-testing.md`](../docs/bale-chess-testing.md) — the three evidence tiers and how to run each.
