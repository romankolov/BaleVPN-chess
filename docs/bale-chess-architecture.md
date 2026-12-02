# Bale Chess architecture — planned integration, not yet implemented

The headless Java module contains local game, protocol and connected-channel session primitives tested over in-memory loopback. A development Android module can attempt Bale authentication and inspect contacts, but is not connected to the match flow and cannot play games. The intended design is: the inviter is the existing client/caller, the acceptor is the server/host, and only the host owns the authoritative chesslib-backed game. Both peers connect via Bale signaling and the LiveKit SFU; there is no separate chess server and no claim of direct IP connectivity.

A game must start only after the call reports connected, a reliable app stream is ready, and hello/welcome complete. Keep the same roles on a rematch, swap colors, and use a new game ID. This behavior is implemented at the connected-channel session layer, but is not wired to actual Bale calls.

## Transport investigation

`LkTunnel::start_server` creates a `NatDispatcher` and starts the existing SOCKS5-specific QUIC acceptor. That is not appropriate for the no-egress requirement. `enable_socks5_server` opens a local proxy, also unnecessary. TUN attaches an IP bridge, and `'I'` frames are lossy IP traffic; neither provides an application byte stream. Raw `'Q'` frames are QUIC datagrams, not themselves a reliable application stream. The new app-only QUIC acceptor and bounded bidirectional stream/JNI bridge do not start NAT, TUN or SOCKS5 and do not change SSRF policy; they have passed native loopback tests. A prototype `NativeCallPort` uses the native managers and stream, but is not connected to the UI and has not been validated over a real Bale call. Existing SOCKS acceptor owns its accepted bidirectional streams and interprets them as proxy requests; it cannot just be used as a chess receiver.

The native call and handle lifecycle, session event pairing, auth expiry handling, channel replacement, and Android foreground service remain to be designed and tested against the actual JNI manager implementation.

## Contacts and privacy

The core requires explicit kind, stable identity, and callability. Unknown metadata is never considered callable; a decoded `UserEntity` alone does not establish callability. The existing native contacts path has not yet been extended and may not expose all needed data. Do not infer kind from a name. Until there is verified callability evidence, those rows stay non-invitable.

The LiveKit SFU relays the call and can access media-carrier plaintext. Existing QUIC uses self-signed certificates without an authenticated trust anchor, so it does not protect against an active SFU man-in-the-middle. Do not send secrets in chat. Never log phone numbers, OTPs, tokens, or private keys. No real-session or privacy guarantee is established by the loopback channel.

## Session lifecycle and limits

`MatchSession` accepts an already-connected `ReliableChannel` and the authenticated remote peer ID supplied by its caller. It does not authenticate the wire-level hello on its own; the call integration must bind the channel to the Bale peer. Mutations and listener callbacks run serially on a daemon executor; the UI must marshal callbacks to the main thread. Hosts validate all moves with chesslib and publish snapshots. `ResumeStore` keeps unfinished host games in memory for ten minutes, keyed by game ID and bound to the authenticated remote peer ID; it does not survive process death, persist chat, or reconnect a call. The receiving peer verifies snapshot FEN/hash against replayed move history. Loopback tests cover the basic flow, not the security or performance of a real transport.

`InvitationController` is a prototype that checks candidates against the core contact list, accepts/declines known callers, limits outgoing call attempts, times out pending invitations, and starts `MatchSession` after a connected channel. It uses a fake call port in tests only. Its `CallPort` currently identifies events only by peer, not call generation: a real adapter must drain stale native events before reusing the controller for a call to the same peer. The controller cannot establish a Bale call by itself.
