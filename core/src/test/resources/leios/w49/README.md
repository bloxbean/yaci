# Musashi w49 fixtures

Captured on 2026-12-10 from the public Musashi relay `leios-node.play.dev.cardano.org:3001` (network magic 164),
which runs ouroboros-leios `rc-2026w49`. The bytes are exactly as served on the wire; nothing was re-encoded.

They play the roles of the w42 fixtures (`../w42/README.md`) in the helper module's tests. Core's tests keep the w42
files.

| File | What it is | Role of w42 |
|---|---|---|
| `block-31395.hex` | certifying block: no own txs, Leios certificate (of EB `8e12de31…`, 1,223 txs), announces EB `d0a14566…` (8,734 bytes) | `block-10026.hex` |
| `block-31396.hex` | certifying block: certifies EB `d0a14566…` (236 txs), announces the next EB (`cf9e9069…`) | `block-10027.hex` |
| `block-31397.hex` | normal block: 68 txs, no certificate, announces EB `adf3847e…`; the child of 31396 | `block-9091.hex` |
| `block-31573.hex` | normal block: 1 tx, no certificate, no announcement | `block-10428.hex` |
| `msg-leios-block-d0a14566.hex` | LeiosFetch `MsgLeiosBlock` `[2, #6.24(bytes .cbor endorser_block)]` for EB `d0a14566…` | `msg-leios-block-f951f865.hex` |
| `msg-leios-block-txs-d0a14566.hex` | LeiosFetch `MsgLeiosBlockTxs` `[4, [* #6.24(bytes .cbor block_transaction)]]`, all 236 txs | `msg-leios-block-txs-f951f865.hex` |
| `tx-ids-31396.txt` | the 236 tx ids of block #31396 in EB order, computed from `msg-leios-block-txs-d0a14566.hex` | `dbsync-10027-tx-hashes.txt` |

Block files are the BlockFetch payload: `[8, [header, block_body]]` (the bytes inside `MsgBlock`'s `#6.24`). All
four headers are 12-item Dijkstra headers.

| Block | Slot | Block hash | Bytes |
|---|---|---|---|
| 31395 | 655205 | `1f246918d375e967f7a6645e8c7d9905080dfbdb8706803fb26ad1b274c32afb` | 969 |
| 31396 | 655229 | `81556ebf6fa867f3aded3544db21b2fe19e41854f31fdf587b8831b6bf4d2266` | 969 |
| 31397 | 655234 | `f3aad64acbe656083e16371126a75e81d44f95a4eb798351e0f20b1e9c57e450` | 89,372 |
| 31573 | 658807 | `1d0b142821edd80aea671e5da667c9e291b5f97db44ebd3e4896102f79f238ea` | 10,926 |

## How they were captured

One raw node-to-node connection per step (a scratch Java program, not in the repository), Yaci's message classes for
the requests only, every reply kept as the bytes received:

1. Handshake with `N2NVersionTableConstant.forLeiosFetch(164)`: the relay accepted **V16**.
2. ChainSync from origin (`FindIntersect []`, pipelined `RequestNext`) to read each header's slot, certificate flag
   and announcement; this is how the blocks above were chosen.
3. BlockFetch `RequestRange(p, p)` for each block; the file is the content of `MsgBlock`'s `#6.24` byte string.
4. LeiosFetch at the EB point `[655205, d0a14566…]` (the slot of 31395, the announcing block, and the EB hash):
   `MsgLeiosBlockRequest`, then `MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(236)).forVersion(16)`. On V16
   the request's bitmap is `{ + uint .size 2 => bytes .size 8 }`, MSB-first 64-bit windows, key k covering txs
   64k..64k+63; the request sent was
   `8303821a0009ff655820d0a1…f672bf0048ffffffffffffffff0148ffffffffffffffff0248ffffffffffffffff0348fffffffffff00000ff`.

## What was checked, and what the tests rely on

- Block hashes follow cardano-ledger 40ab7c1582: `blake2b-256(header_body bytes ‖ raw KES signature bytes)`, with
  no array or byte-string framing. Computed from the files with a separate CBOR scanner, each equals the hash in the
  sync trace of this branch (31,624 prev_hash links checked from genesis).
- **31396's prev_hash is the new-rule hash of 31395's header** (`1f246918…`); the whole-header hash of 31395,
  `ec849e44…`, is not. 31397's prev_hash is 31396's hash.
- **31395 announces 31396's EB**: its header's announcement is `[d0a14566ac4cb78567d19d8cb1615f080dabadd5d151d98c938701ce4927f672,
  8734]`. 31396 has a Leios certificate and no own transactions.
- The EB hash is `blake2b-256` of the 8,734 bytes inside the `#6.24` of `MsgLeiosBlock` (8,741 bytes in all). Unlike
  w42, the endorser block is wrapped in `#6.24` on the wire.
- The EB is a map of 236 entries `blake2b-256(tx bytes) => length(tx bytes)`, over the bytes inside each
  transaction's `#6.24` (the block encoding, `[body, witnesses, is_valid, aux]`). Each of the 236 transactions of
  `MsgLeiosBlockTxs` (308,220 bytes) matches its entry in order; each is 1,301 bytes, 307,036 in all.
- There is no db-sync for w49. `tx-ids-31396.txt` holds `blake2b-256(transaction_body bytes)` of each transaction
  of `MsgLeiosBlockTxs`, in EB order, computed independently of Yaci's parser. As a cross-check,
  `sha256` of the ids (each followed by `\n`) starts `26cc23b6553f0656`, the digest the full sync recorded for the
  236 transactions Yaci delivered with block 31396.
- 31397 has 68 transactions and 31573 has 1 (Yaci's `BlockSerializer`, and the sync trace).
