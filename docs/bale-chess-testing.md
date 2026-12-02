# Bale Chess — testing and evidence

This document separates **what has actually been executed** from **what has
not**. Three tiers:

| tier | scope | executed here? |
|------|-------|----------------|
| **A. JVM unit / protocol / state machine** | rules adapter, framing, envelope, snapshot codec, sequencing, session state machine, contacts, chat, PGN | ✅ yes, on GitHub Actions |
| **B. Loopback two-instance + Android fake-core** | two full cores over an in-process call network; Android presenters against stub actions/views | ✅ yes, on GitHub Actions |
| **C. Real two-account Bale calls** | two real Bale accounts, real call, real app-stream, real devices | ❌ **NOT RUN — needs two accounts** |

**Loopback is not Bale connectivity.** Tier B proves the protocol and the
session logic; it says nothing about Bale's servers, real call setup, the JNI
shim at runtime, or Android UI behaviour on a device. Only tier C does.

Continuous integration: `.github/workflows/bale-chess.yml` (workflow
**Bale Chess**) runs on every push:

| job | command | tier |
|-----|---------|------|
| `core-jvm` | `./gradlew :bale-chess:test` | A + B (core half) |
| `app-unit` | `./gradlew :bale-chess-app:testDebugUnitTest -Pbale.chess.skipNative=true` | A + B (Android presenters) |
| `rust-app-stream` | `cargo test -p lktunnel --lib app_stream`; host `cargo check -p lktunnel-jni` | A (transport) |
| `android-app` | `./gradlew :bale-chess-app:assembleDebug` (NDK + cargo-ndk) | build proof |

### Latest executed evidence

| field | value |
|-------|-------|
| workflow run | [`Bale Chess` #46995753654](https://github.com/romankolov/BaleVPN-chess/actions/runs/46995753654) |
| branch | `arena/7f2e913f-balevpn-chess` (later commits touch documentation only) |
| `core-jvm` | ✅ success — `:bale-chess:test` + `:bale-chess:loopbackDemo` transcript |
| `app-unit` | ✅ success — `:bale-chess-app:testDebugUnitTest` |
| `rust-app-stream` | ✅ success — `cargo test -p lktunnel --lib app_stream`, `cargo check -p lktunnel-jni` |
| `android-app` | ✅ success — `:bale-chess-app:assembleDebug` + `assembleDebugAndroidTest`, APK artifact `bale-chess-debug-apk` |
| tier C | ❌ **NOT RUN** |

The instrumented test (`ChesslibSmokeTest`) is **compiled** by the APK job but
has not been executed on a device or emulator; it only counts as evidence once
run there.

---

## Tier A — JVM unit / protocol / state machine

Runs on a plain JVM. No Android, no device, no network, no Bale account.

```bash
./gradlew :bale-chess:test          # everything below
./gradlew :bale-chess:test --tests 'ai.bale.chess.ProtocolTest'
```

| test class | covers |
|------------|--------|
| `CoreTest` | chesslib adapter: legal/illegal UCI, promotion, FEN round-trip, check/checkmate/stalemate detection, `GameServer` turn/ply/hash enforcement, forced draw/resign, PGN export |
| `ProtocolTest` | 4-byte framing at every split point, coalesced frames, invalid lengths (`-1`, `0`, `65537`, `MAX`), oversized frame → `onProtocolError` + close, pre-listener frame buffering, envelope version/`seq`/`type`/trailing-JSON/array/field-redefinition rejection, snapshot round-trip and strictness (missing/wrong-typed fields, history/ply mismatch, foreign game id), unknown optional message type ignored |
| `SnapshotValidatorTest` | joiner-side validation: bad FEN, ply vs history mismatch, wrong turn/check, hash mismatch, game-id mismatch |
| `MatchSessionTest` | handshake (hello/welcome/state), move application on both roles, reject paths (illegal, out-of-order ply, gap, duplicate), hostile peer framing (`ILLEGAL_MOVE` leaves the position untouched), draw offer/decline/withdraw/accept, rematch colour swap and new game id, chat across game end but not across session end, heartbeat → `RECONNECTING` → snapshot recovery, host-owned resume slot and expiry, joiner accepting a snapshot across a gap but not a foreign game |
| `ContactsTest` | classification of users/groups/channels/bots/unknowns, missing ids, duplicates (non-user wins), self filtering, repeated-cursor stop, refresh failure keeps the last list and reports `CONTACTS_UNAVAILABLE`, invitation candidates are unique and callable-only, search by name and peer id |
| `PgnTest` | checkmate, resignation, agreed draw, ongoing `*`, quote/backslash escaping, tags |
| `ChatService` (inside `MatchSessionTest`/`CoreTest`) | 1–500 code points, sanitization, 5-token burst + 1/s refill, 200-message history cap, duplicate `msgId` ignored |

## Tier B — loopback two-instance and Android fake-core

### B1. Two full cores in one JVM (`LoopbackFlowTest`)

```bash
./gradlew :bale-chess:test --tests 'ai.bale.chess.LoopbackFlowTest'
./gradlew :bale-chess:loopbackDemo     # prints the transcript + PGN
```

`LoopbackHarness` wires two complete `ChessSession`s through
`LoopbackCallNetwork` (an in-memory `CallPort`) and `LoopbackByteStream`
pairs with deliberately tiny chunks (3–7 bytes) so framing is exercised across
read boundaries. Both peers run the real `MatchSession`, the real `GameServer`,
the real chat service and the real resume store.

Scenarios:

* **full game, chat, resignation, PGN, rematch** — full legal game, SAN/PGN
  output, resignation result, colours swapped on rematch, new `gameId`.
* **mid-call drop and resume** — the call drops at a live position; a new call
  with a fresh `ResumeStore`-backed harness resumes the same game id and ply via
  `invite(candidate, resumeGameId)`.
* **resume expiry** — advancing the clock past the 10-minute window yields a
  brand-new game (ply 0, new id) instead of a stale one.
* **decline ends both peers** with `DECLINED`.
* **contacts list only players** — non-invitable contacts never appear as
  candidates, and inviting a non-player is refused by the core.

### B2. Android presenters against a fake core

```bash
cd bale-vpn-android
./gradlew :bale-chess-app:testDebugUnitTest -Pbale.chess.skipNative=true
```

The Android module's decision logic is pure Java, so it runs on the JVM with a
recording `GamePresenter.Actions` / `ContactsPresenter.Actions` (the fake core)
and a recording view:

| test class | covers |
|------------|--------|
| `GamePresenterTest` | piece selection and legal-target dots, move forwarded to the core (board never advances on its own), not-your-turn and reconnecting guards, illegal-target reset, own-piece reselection, explicit promotion picker (4 choices, input blocked until chosen), checkmate banner/rematch, draw offer/decline, chat length limit, duplicate chat delivery, reject surfacing, orientation for both colours |
| `ContactsPresenterTest` | only core-classified callable users are invitable, greyed rows with reason text, invite/cancel flow, search by name and peer id, `MISSING_ACCESS_HASH` never invitable, busy state blocks duplicate refresh |

These tests do **not** prove Android rendering, lifecycle or JNI behaviour.

### What tier B explicitly does not prove

* No Bale server, auth, call setup or media is involved.
* The JNI shim is compiled (CI) but not executed here.
* No device, no instrumentation tests, no UI rendering.

---

## Tier C — real two-account Bale calls

> ### NOT RUN — needs two accounts
>
> There are no Bale accounts (or phone numbers able to receive the SMS code) in
> the environment where this code was produced, so the real-account path was
> **not** executed. Nothing in this repository claims otherwise. The loopback
> tiers above are not evidence of Bale connectivity.

### Prerequisites

* Two Android devices (or one device plus an emulator, both API 24+) with
  network access.
* Two **different** Bale accounts (two phone numbers able to receive SMS), each
  already able to call the other in Bale.
* The debug APK built with the native shim (see below).
* Optional but recommended: `adb logcat -s bale-chess:*`, and a second terminal
  for the second device.

### Build the APK

```bash
cd bale-vpn-android
# one-time: NDK 28.0.13004108, Rust targets, cargo-ndk
cargo install cargo-ndk --locked
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
./gradlew :bale-chess-app:assembleDebug
adb install -r ../bale-chess-app/build/outputs/apk/debug/bale-chess-app-debug.apk
```

(`-Pbale.chess.skipNative=true` must **not** be used for device testing: it skips
cross-compiling `liblktunnel_jni.so`.)

### Procedure

1. **Sign in on both devices** with the two accounts (phone → SMS code → optional
   display name). Expect "Signed in as <name>".
2. **Contacts**: each device lists its Bale contacts. Confirm that only callable
   users have an enabled **Invite** button, and that groups/bots/unknown rows are
   greyed with a reason.
3. **Place the call** on device A: tap **Invite** on the other account.
   * A must show "Calling…" then "Connecting the call…".
   * B must show an incoming **Chess call** dialog with the caller's display
     name.
4. **Accept** on B. Both devices must reach the game screen with the same
   starting position; the joiner plays White in the first game and the board is
   oriented accordingly on each device.
5. **Play** alternating moves (including one capture, one check and one
   promotion — the promotion picker must appear). Verify:
   * each device shows the same position after every move,
   * the move list (SAN) matches on both,
   * an illegal local move is blocked by the UI,
   * a move made while the opponent is not looking still arrives in order.
6. **Chat**: send messages both ways; verify order within each sender and the
   500-character limit.
7. **Draw**: offer on A, decline on B, then play a move on A (offer withdrawn);
   offer again and accept → result "Draw — agreement" on both.
8. **Rematch**: offer from either side, accept → same call, new game, colours
   swapped, ply 0.
9. **Resign** in the rematch → correct winner/termination and PGN.
10. **Resume**: start a game, then drop one device's network briefly or kill the
    call, and re-invite the same peer within 10 minutes → the game must resume at
    the same ply. Repeat after 10 minutes → a fresh game must start.
11. **Backgrounding**: press Home during a live game; the foreground notification
    ("Chess call in progress", no names/numbers) must be present and the game must
    still be playable when returning (rotation must not drop the call).

### What to record

For each step: device, action, expected, observed, and the relevant `logcat`
lines (no tokens or phone numbers). For a failure, capture:

```bash
adb logcat -d -v time | grep -Ei 'bale|chess|lktunnel' > bale-chess-logcat.txt
```

If any step cannot be executed (for example no second account available), keep
this section marked **NOT RUN** and state exactly which steps are missing — do
not substitute loopback results.

### Known gaps to verify first in tier C

* `NativeCallPort` mapping onto `ClientTunnelManager`/`ServerTunnelManager`
  (admission codes 0/1/2, `onConnected` after the app stream opens).
* `NativeContactSource` metadata on a real contact list (access hashes present,
  callability as expected).
* Android 13+ notification permission and foreground-service start on API 34.

---

## Requirement → evidence map

| requirement | evidence |
|-------------|----------|
| no hand-rolled rules | `CoreTest`, `PgnTest`; `ChessGame` only delegates to chesslib |
| framing (4-byte BE, 64 KiB, partial/coalesced) | `ProtocolTest` |
| envelope + version + strict payloads | `ProtocolTest` |
| host authority / no move forcing | `MatchSessionTest` (illegal, duplicate, gap, hostile) |
| draw offer/withdraw/accept | `MatchSessionTest`, `LoopbackFlowTest` |
| rematch keeps call, swaps colours, new id | `MatchSessionTest`, `LoopbackFlowTest` |
| resume window / expiry | `MatchSessionTest`, `LoopbackFlowTest` |
| chat limits and history | `MatchSessionTest`, `GamePresenterTest` |
| contacts eligibility | `ContactsTest`, `ContactsPresenterTest` |
| reconnect/heartbeat | `MatchSessionTest` |
| Android UI decisions | `GamePresenterTest`, `ContactsPresenterTest` (fake core, JVM) |
| Android UI on a device | **not executed** — tier C |
| real Bale call end-to-end | **NOT RUN — needs two accounts** — tier C |
