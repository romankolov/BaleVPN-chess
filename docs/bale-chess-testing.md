# Bale Chess testing — observed status

## A. JVM unit / protocol / state-machine

**27 JVM tests passed** using the ordinary `./gradlew :bale-chess:test` command with JDK 17. They cover chesslib validation, local match/session and fake call state, framing/JSON, sequence gaps, contacts, chat, heartbeat, snapshot-result validation, snapshot immutability and in-memory resume. An earlier JDK 11 build required a local dependency mirror due to a TLS handshake failure. A JDK 17 run under severe concurrent memory/CPU pressure timed out on six tests; after other builds finished a rerun passed. These tests do not prove Android or Bale integration.

## B. Loopback / Android / native

- In-memory Java loopback: two match instances exercised Fool's Mate, chat, draw decline/withdraw/accept, resignation, rematch/color swap, snapshot request, illegal-move rejection, duplicate/gap handling, heartbeat, and in-memory cross-call resume/expiry. This is not Bale connectivity.
- `cd lktunnel-rust && cargo test --workspace`: **41 library tests and 5 integration tests passed**, including four dedicated app-stream loopback tests; two doc tests were ignored. Tests check bounded frames, bidirectional data, hostile lengths, handshake timeout/retry, cleanup and absence of NAT/SOCKS for the app stream. The handshake retry test was additionally run eight times successfully after fixing an intermittent stale-handshake stall. This loopback bypasses Bale, LiveKit and RTP.
- `cargo check -p lktunnel-jni` passed on the host after the cancellation-cleanup and call-adapter changes. This is not an Android runtime test.
- Android development app Java/Kotlin compilation passed using `:bale-chess-app:compileDebugJavaWithJavac -x :androidApp:cargoBuild`. This deliberately excluded native cross-compilation. A complete APK build and Android instrumented smoke test are not yet verified. The smoke test exists at `bale-chess-app/src/androidTest/.../ChesslibSmokeTest.java` and must be run on a device or emulator with `cd bale-vpn-android && ./gradlew :bale-chess-app:connectedDebugAndroidTest` after installing the SDK/NDK and building native libraries. Android chesslib compatibility is still unproven until it runs.
- No Android UI/fake-core or JNI lifecycle tests have run. The current app is an explicitly incomplete development screen, not an online chess app.

## C. Real two-account Bale call

**NOT RUN — needs two accounts**, OTP access, two devices, and completion of Android call/UI integration. Once implemented: build/install on both devices; authenticate each account without recording OTPs or tokens; ensure both accounts are contacts; invite and accept; verify a complete game, chat, disconnect/reconnect, resign and rematch; verify hangup closes calls and native resources; repeat for expiry and both roles. Do not record sensitive identities or chat data. These steps are not yet executable against the current app.

## Other regression suites

The full `lktunnel-rust` workspace passed as above. `bale-signaling-rust` workspace: 93 tests passed, one doc test ignored. Other Rust workspaces and the existing Android app tests have not been run. No claim of their regression status is made.
