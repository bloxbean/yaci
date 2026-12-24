# Linear Leios spec tracking

Last updated: 2026-12-11 (branch `feat/leios-w49`, ADR 0016, ADR 0018). Network pin last verified: 2026-12-11.

> How to track upstream sources, the release cadence and the re-pin procedure:
> [leios-musashi-source-tracking-guide.md](leios-musashi-source-tracking-guide.md). Per-step record: `adr/leios-todo.md`.

## Current

> **w42-era prototype chains are no longer supported.** From CCL `0.8.0-pre9` (cardano-ledger `40ab7c1582`, Musashi
> `rc-2026w49`), the hash of a Leios (12-item) header is Blake2b-256 of the header body and the KES signature, not of
> the whole header. Chains made by the w42-era and earlier prototypes recorded whole-header hashes, so on them the
> block hashes Yaci reports do not match the next block's `prev_hash`. Sync a network that runs `rc-2026w49` or later.

Yaci targets what Musashi **`rc-2026w49`** runs (live since 2026-12-05, built from the Leios branches). Upstream
sources read for this pin: ouroboros-network `7732e7ec` (Leios), ouroboros-consensus `9a86feeb` (`leios-main`),
cardano-ledger `4c43974d0e`.

| Layer | Pinned to | Where in Yaci |
| :--- | :--- | :--- |
| Ledger CBOR: Dijkstra blocks, headers, transactions, EB references, EB transactions | **CCL `0.8.0-pre9-SNAPSHOT`** ledger-cbor (`gradle/libs.versions.toml`). It hashes a Leios header as blake2b-256(header_body ‖ raw KES signature), following cardano-ledger `40ab7c1582`. Pin a released `0.8.0-pre9` before release | Yaci maps CCL's views to its models; it has no ledger parser of its own (ADR 0016 D1) |
| Header: `header_version_info` | same CCL | `HeaderBody.highestSupportedMajorVersion` and `HeaderBody.softwareTag` (null for other headers) |
| N2N handshake | **V16**, 4-item version data, as on the Leios branches (Peras is V17 on ouroboros-network main and Leios). cardano-node 11.2.0 defines V16 with a fifth item, `perasSupport` | Offered on the side connection and on the one-connection path. If the peer cannot decode a version above V15, Yaci drops it and reconnects at once |
| Mini-protocols `leios-notify` (18) and `leios-fetch` (19): from V16 the EB in `MsgLeiosBlock` is `#6.24`-wrapped (#259) and the `MsgLeiosBlockTxsRequest` bitmap is `{uint16 => 8-byte MSB-first window}` (#272) | LeiosFetch codec at ouroboros-consensus `9a86feeb` | core agents (ADR 0007); payloads are kept as the bytes received (ADR 0016 D2); the bitmap encoding follows the accepted version |
| Complete blocks | n/a (Yaci behaviour) | `BlockSync`, `BlockRangeSync` (ADR 0016 D3 to D5). Both use one connection by default (ADR 0018); `-Dyaci.leios.oneConnection=false` switches back to the side connection |

Fixtures for this pin: `core/src/test/resources/leios/w49` (live bytes; see its README). The helper tests use w49; the
core tests keep the w42 files and `core/src/test/resources/leios/haskell-w42`.

Verified on 2026-12-10/11:

- Full Musashi `rc-2026w49` sync from genesis to tip over one connection: 31,942 blocks, every `prev_hash` link
  valid, 6,093 certifying blocks, 0 EBs missing, about 11 to 17 minutes.
- Side-connection path: PASS in 1 h 40 min.
- Local 3-pool devnets on `rc-2026w49` (node 11.3.0.164) and on node 11.2.0 (Conway to Dijkstra at epoch 1): PASS.

Open:

- The WARN "An active channel is already attached to this agent" appears 6 times per full one-connection Musashi
  run. Cause not traced.
- Pin a released CCL `0.8.0-pre9`.
- The `BlockSync` one-connection path (ADR 0018 D10) and the parent lookup on the main connection (D4b) are done on
  branch `feat/leios-blocksync-one-connection`; D4c's side connection stays (owner decision).

Activation is by era: a Dijkstra block whose header has `leiosCertInBody == true` triggers EB completion. Nothing in
Yaci checks the network magic, and N2N version 15 alone is not treated as a Leios signal. The LeiosFetch side connection
accepts only V15 or later.

There is no runtime protocol-profile switch. Yaci tracks one spec snapshot per release; a format change is a CCL
change first (ADR 0016, Consequences).

## History

| Scope | Pinned to | Status |
| :--- | :--- | :--- |
| Mini-protocols 18/19 + Yaci-side serialization (ADR 0007/0010) | blueprint `leios-prototype` @ `188183b3` (2026-06-29); node releases w25/w26 | mini-protocols kept; serialization superseded by ADR 0016 |
| Block restructure (ADR 0011) | blueprint `leios-prototype` @ `93276ab` sync, head `cb1de23` (2026-07-06); node release `prototype-2026w27` | superseded |
| w40a re-pin (3-item body, `block_transaction`, all Dijkstra CDDL structures) | `prototype-2026w40a`: ouroboros-consensus `cbd10033`, cardano-ledger `d93c6546` | superseded on 2026-10-20 |
| w42 re-pin on the `next-leios` stack (Yaci-side parsers) | `rc-2026w42` | replaced by CCL parsing on `feat/leios-on-next` (ADR 0016) |
| w42 with CCL parsing (`feat/leios-on-next`) | `rc-2026w42`: ouroboros-leios `49f7c4a2`, cardano-node `2d6a2a66`, ouroboros-consensus `840e789b`, cardano-ledger `9df9f98c`, ouroboros-network `96ee6e0e`; CCL `0.8.0-pre8` | superseded by `rc-2026w49` on 2026-12-11 (`feat/leios-w49`) |
