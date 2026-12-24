# Golden N2C transcript: Ogmios v7.0.0 against cardano-node 11.0.1 (preview)

A real Ogmios v7.0.0 drove a real cardano-node 11.0.1 over the node-to-client unix socket. A recording proxy sat
between them and logged every mux segment in both directions. This is the conformance corpus for the N2C server:
exactly Ogmios's requests and cardano-node's bytes for each call below.

| | |
|---|---|
| Captured | 2026-12-21, about 08:35Z |
| Network | preview (network magic 2) |
| Chain at capture | tip slot 131185987, block height 4979808, hash `804c0e3dd61e07709c93ebd70d48f2153cf5b3cea5ae1a1b7e3b46e1e42b1217` |
| cardano-node | `ghcr.io/intersectmbo/cardano-node@sha256:007da778998d0bdb043fb834c62b9da1c95e33610f31f6f9cccab29a945e2b99` (11.0.1) |
| Ogmios | `docker.io/cardanosolutions/ogmios@sha256:8892ef5f77b94f1c95427cf9f2b40e6235a32b27a8b1e378db02289f3991617f` (v7.0.0) |
| Recorder | `python@sha256:608ead88b4be5e5f73e861b3fc7cc07076c9565a907051140a252e4d7be36534` |

The tip above is the rig's when the capture was set up. The chain moves while the driver runs: the tips the node
reports inside the transcript go from slot 131186031 to 131186040 over the 33 seconds recorded.

## Files

- `transcript.jsonl`: 236 lines, one JSON object per mux segment, in the order the recorder wrote them.
  `{"conn": int, "dir": "c2s"|"s2c", "proto": int, "ts": float, "hex": str}`.
  `conn` is the 1-based connection counter, `dir` is `c2s` (Ogmios to node) or `s2c` (node to Ogmios), `proto` is the
  mini-protocol number with the mux responder bit stripped, `hex` is the segment payload only (the 8-byte mux header is
  not included). sha256 `b3e20ed36ff3175c516e93e60eaf4c7097a5b67569c96673ff5b1e0962e60b68`.
- `driver-responses.json`: the 18 JSON-RPC responses Ogmios gave the driver, keyed by call name. Later tests compare
  the server's JSON against these. sha256 `fa38f4bd7cc71cbe44c510a45591291db78beb8ef2bad168103e74efee19de79`.

Mini-protocols: 0 handshake, 5 chain-sync, 6 local-tx-submission, 7 local-state-query, 9 local-tx-monitor.

No segment carries a message split across segments (the largest payload is 9613 bytes), and none carries more than
one. Per (conn, proto, direction) the segments still concatenate to whole CBOR messages.

## Connections

Connection 1 is Ogmios's own chain follower. It was opened before recording was turned on, so the transcript has no
handshake for it: it starts with a RollForward the node sent in answer to a request made earlier. Every other
connection starts with a handshake (Ogmios proposes versions 17 to 23 with data `[2, false]`; the node accepts 23).

For each WebSocket the driver opened, Ogmios opens two node connections at the same moment: a *session* connection
(local-state-query `MsgAcquireVolatileTip`, plus the local-tx-monitor loop acquire / next-tx / acquire that is Ogmios's
mempool follower) and a *request* connection that carries the call itself. The pairs show in the timestamps.

| Driver call (one WebSocket each) | Session conn | Request conn | What the request connection carries |
|---|---|---|---|
| `queryNetwork/tip` | 2 | 3 | LSQ: acquire tip, GetCurrentEra, GetChainPoint, release |
| `queryLedgerState/eraSummaries` | 4 | 5 | LSQ: acquire tip, GetCurrentEra, GetInterpreter (era history), release |
| `queryLedgerState/protocolParameters` | 6 | 7 | LSQ: acquire tip, GetCurrentEra, GetCurrentPParams (Conway), release |
| `queryLedgerState/tip` | 8 | 9 | LSQ: acquire tip, GetCurrentEra, GetLedgerTip, release |
| `queryLedgerState/utxo` | 10 | 11 | LSQ: acquire tip, GetCurrentEra, GetUTxOByTxIn (3 known refs + 1 unknown), release |
| `evaluateTransaction` | 12 | 13 | Conn 12 does everything: LSQ acquire tip, re-acquire, GetCurrentEra, GetCurrentPParams, GetSystemStart, GetInterpreter, GetUTxOByTxIn (empty result), release, acquire; plus the monitor loop. Conn 13 is handshake only |
| `submitTransaction` | 15 | 14 | Conn 14 is local-tx-submission: MsgSubmitTx, MsgRejectTx. Conn 15 is the session connection |
| mempool group: `acquireMempool`, `hasTransaction`, `nextTransaction`, `sizeOfMempool`, `releaseMempool` | 17 | 16 | Local-tx-monitor: acquire, 4 x MsgHasTx (Ogmios tries the one random id under each era tag 6, 5, 4, 3; each answered false), MsgNextTx (answered MsgReplyNextTx with no tx), MsgGetSizes (capacity 178176, size 0, 0 txs), release |
| chain-sync group: `findIntersection` origin, tip, 10 behind tip, then 3 x `nextBlock` | 18 | 19 | Chain-sync only: three MsgFindIntersect, three MsgRequestNext |

Protocols seen per connection: 1 `[5, 7]`; 2 to 12 mixes of `[0, 7, 9]`; 13 `[0]`; 14 `[0, 6]`; 15 `[0, 7, 9]`;
16 `[0, 9]`; 17 and 18 `[0, 7, 9]`; 19 `[0, 5]`.

Two results worth knowing before writing the server:

- `submitTransaction` of an already-spent transaction did not give `BadInputsUTxO`. cardano-node 11's mempool
  pre-check rejects it first, and Ogmios reports error 3997, "All inputs are spent. Transaction has probably already
  been included". On the wire (conn 14) the node answers MsgSubmitTx with MsgRejectTx whose Conway failure is that text, not a structured `BadInputsUTxO`.
- `evaluateTransaction` of a recent Plutus transaction gave Ogmios errors 3010/3004: the transaction's inputs were
  missing from the UTxO set (they were spent by then), so the node's `GetUTxOByTxIn` result was empty and Ogmios
  could not evaluate the scripts.

## Reading it

Use `N2cTranscript.load("/n2c/golden/node-11.0.1-preview/transcript.jsonl")` from
`com.bloxbean.cardano.yaci.core.n2c.golden` (test sources). `messages(conn, proto, clientToServer)` gives whole
CBOR messages in order; `exchanges(conn, proto)` pairs each client message with the server messages that followed it
before the client's next one (none after MsgRelease and MsgDone; two for chain-sync MsgAwaitReply plus the later
MsgRollForward).
