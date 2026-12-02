# Bale Chess implementation status

**Incomplete development build — not a playable online product.**

- `bale-chess/`: chesslib-backed game, connected-channel match protocol, draw/rematch/chat, heartbeat, validated immutable snapshots and in-memory resume, plus a prototype invitation controller. JVM and two-instance in-memory tests pass. Android integration is not complete.
- `lktunnel-rust/lktunnel/src/app_stream.rs`: dedicated QUIC application stream with bounded framing, flow control and teardown. Native loopback tests pass; no NAT, TUN or SOCKS is started for this stream. It is not yet connected to a real Android call flow.
- `bale-vpn-android/rust/lktunnel-jni/src/app_stream.rs`, `chess_calls.rs`, and `bale-chess-app/.../NativeAppStream.java` / `NativeCallPort.java`: JNI channel and prototype call adapter. Host JNI compilation was checked; real call behavior, cancellation and lifecycle have not been verified on a device.
- `bale-chess-app/`: development Android module with an auth/contact inspection screen. It explicitly disables invitations because its current JNI contact API does not expose eligibility, and includes an unconnected board component, but does not wire it, the call adapter, chat, or the match flow into the screen. Android Java compilation passed excluding the native build; the native call adapter remains untested. The APK build is not proof of a working game.

## Remaining blockers

Integrate and verify the prototype `CallPort` adapter, including cancellation/discard and strict native event pairing; expose actual contact identity metadata and a defensible source of callability without guessing; connect the UI to the core and native stream; wire the board and promotion component and implement chat and game controls; handle lifecycle and foreground service; implement channel replacement/reconnection and process-death behavior; run Android UI and instrumented chesslib tests, native lifecycle tests, and remaining repository regressions. Finally run a real test with two Bale accounts and OTP access. The current module is not ready for that test. See `docs/bale-chess-testing.md` for observed results and limitations.
