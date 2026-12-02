# Bale Chess core — work in progress

This module is a **headless Java library**, not a finished chess application. It currently provides a chesslib-backed `GameServer`, contact classification/pagination, bounded chat, JSON envelope and stream framing, sequence tracking, a connected-channel `MatchSession`, a prototype invitation controller, in-memory resume storage, transport interfaces, and a test-only loopback channel. It has no Android dependencies.

From the repository root, with JDK 11+ and access to Maven Central and JitPack:

```sh
./gradlew :bale-chess:test
```

Chesslib is pinned to 1.3.7. The artifact URL on Maven Central returned HTTP 404 in this environment; the build also declares JitPack. Android compatibility is **not verified**.

## Local API example (no network)

```java
GameServer game = new GameServer("example", PlayerColor.BLACK, "host", "joiner");
MoveResult result = game.applyMove(PlayerColor.WHITE, 1, "e2e4", null, null);
GameSnapshot current = result.snapshot();
```

Import classes from `ai.bale.chess.chess` and `ai.bale.chess.model`. The match layer assumes an already-established channel and independently authenticated peer identity. Host and joiner can be exercised using the loopback tests, but no real Bale network quickstart is possible until real call adapters and a native channel exist. `LoopbackChannel` is an in-memory test utility, **not** Bale connectivity.

Chesslib supplies move generation and legality; moves are fully validated. Threefold repetition and the fifty-move rule are **automatic**, as are stalemate and insufficient-material draws. FEN-loaded positions do not carry prior repetition history; restore a standard game by supplying and validating its complete UCI history. `GameServer.game()` returns a defensive copy, not the live authoritative state.

Only explicit `USER` + stable identity + `CALLABLE` contact metadata is invitable. Missing callability is unknown and not invitable. The native contact source still needs to be implemented; no actual Bale contact has been classified or tested here.

**Not implemented:** JNI-backed Bale call/invitation integration, reconnecting channel establishment, process-death persistence, PGN export, a complete Android application and real-account testing. A native QUIC app stream and JNI wrapper exist but are not wired to calls. The connected-channel session, resync and in-memory cross-call resume have only been tested with loopback and are not production-ready. Do not ship this module as a finished product.
