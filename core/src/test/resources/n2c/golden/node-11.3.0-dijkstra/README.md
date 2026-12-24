# Dijkstra GetCurrentPParams

These are complete MsgResult payloads (without the mux header) from cardano-node 11.3.0
at 7dbbe7a9217ba3a7f8d1c1cbc7aad7e66f0ee917 on a local magic 42 network with
TestDijkstraHardForkAtEpoch set to 0. The node reported era 7 and protocol version 12.0.

Negotiate N2C V23 or V24, acquire the volatile tip (8108 on protocol 7) and send
82038200820082078103. The default genesis response in pparams.hex was identical
on both versions. For pparams-leverage.hex start a fresh database with
maxPledgeLeverage set to 25 and perasBootstrapRound set to null. This second
capture on V24 exercises the opposite encodings of both optional fields.

The bundled cardano-cli queries GetGenesisConfig before GetCurrentPParams.
The two genesis files contain its MsgResult for 8203820082008207810b from
the same node. The V23 payload has 15 fields and the V24 payload has 16.
