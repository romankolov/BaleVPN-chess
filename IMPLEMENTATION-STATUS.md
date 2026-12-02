# Bale Chess — implementation status (pointer)

This file used to hold a running status log. The authoritative documents are:

* [`bale-chess/README.md`](bale-chess/README.md) — what the core is, how to build and test it.
* [`docs/bale-chess-architecture.md`](docs/bale-chess-architecture.md) — components, authority, threading, BaleVPN changes.
* [`docs/bale-chess-protocol.md`](docs/bale-chess-protocol.md) — wire format and state machines.
* [`docs/bale-chess-testing.md`](docs/bale-chess-testing.md) — the three evidence tiers.

Delivered:

* `bale-chess/` — headless pure-Java core (rules via chesslib 1.3.7, protocol,
  sessions, contacts, chat, resume, loopback harness).
* `bale-chess-app/` — Android Java application (auth, contacts, board with touch
  moves + legal targets + promotion picker + auto-flip, SAN list, chat, resign,
  draw, rematch, connection indicator, foreground service, lifecycle-safe
  container). Presenter logic is unit-tested on the JVM.
* Additive BaleVPN changes: raw byte application stream in `lktunnel`, a
  metadata-rich contact accessor in `bale-signaling`, matching JNI exports and a
  public `BaleAuthNative`.
* CI: `.github/workflows/bale-chess.yml` (core JVM tests, app unit tests, Rust
  app-stream tests + Android JNI check, debug APK build).

Not executed here: **real two-account Bale calls** (tier C). See
`docs/bale-chess-testing.md` for the exact procedure; nothing in this repository
claims that path has passed.
