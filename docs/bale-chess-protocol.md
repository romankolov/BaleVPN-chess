# Bale Chess protocol — connected-channel prototype

Current code implements a UTF-8 JSON envelope codec, a 4-byte big-endian length-prefix codec (1–65536-byte payload), and a connected-channel match dispatcher with hello/welcome, host snapshots, and basic sequence recovery. This is a prototype exercised with loopback, not a claim of real Bale interoperability. The call adapter must deliver complete frames; framing belongs below `ReliableChannel`.

Every envelope has `v: 1`, `type: string`, `seq: positive integer`, and `gameId: string` where applicable. Unknown optional fields should be tolerated; unknown major versions are rejected. Sequences are monotonic per sender per session. Duplicates should be acknowledged without reapplication; a gap should request an authoritative host snapshot. Reset after snapshot must be authenticated and coordinated. A host responds to duplicates with a snapshot; a gap causes a host snapshot or a joiner `sync_request`. The host drops the gap message rather than applying it; the sender must retry its intent after reconciliation. There is no general-purpose acknowledgement for every message.

| type | planned sender | fields beyond envelope |
|---|---|---|
| hello | both | player name, peer id, optional resume game ID and color preference, capabilities/protocol range |
| welcome | host | assigned color, initial FEN, host color, player names, resumed |
| move | joiner | ply, UCI, resulting FEN, stateHash |
| state | host | FEN, ply, last UCI, turn, in-check, game-over, winner/reason, UCI history, chat cursor, stateHash |
| reject | host | ref seq, reason code |
| resign | both | none |
| draw_offer | both | none |
| draw_response | both | accept; optional reason |
| rematch_offer | both | none |
| rematch_response | both | accept |
| chat | both | msgId, plain text |
| ping / pong | both | timestamp (timestamp; heartbeat runs every ten seconds by default, with reconnecting after missed replies) |
| sync_request | joiner | none |
| error | both | code, message |
| bye | both | reason |

Moves must be UCI, with explicit q/r/b/n promotion. The host validates each move; only `state` commits client state. Planned reject codes: `ILLEGAL_MOVE`, `OUT_OF_ORDER`, `GAME_OVER`, `BAD_PROMOTION`, `HASH_MISMATCH`, `UNAUTHORIZED`. Host uses chesslib zobrist key (unsigned decimal string) and sends FEN for synchronization.

Draw offer should persist until the opponent responds, the offering player makes a move (send `draw_response` with `accept:false` and `reason:WITHDRAWN`), or game ends. On accepted rematch, the host issues a new game ID, swaps colors, retains the call and chat, and starts a standard position. After call drop, host may resume an unfinished game within 10 minutes if `hello.resumeGameId` matches; otherwise it starts fresh. These paths have loopback tests, but no actual call/JNI integration. Resume storage is in-memory and must be explicitly shared by the host across calls; it is bound to the peer identity supplied by the call layer. A FEN alone cannot reconstruct repetition history.

Result reasons: `CHECKMATE`, `RESIGNATION`, `STALEMATE`, `THREEFOLD_REPETITION`, `FIFTY_MOVE_RULE`, `INSUFFICIENT_MATERIAL`, `DRAW_AGREEMENT`, `ABANDONED`. The local adapter implements automatic threefold and fifty-move draws, not player-claim semantics. Chat helper accepts 1–500 Unicode code points after trimming and stripping ISO control characters, with a five-message burst and one message per second refill. Oversize, empty, and excess messages produce a soft error, not delivery.
