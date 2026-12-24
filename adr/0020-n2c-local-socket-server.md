# ADR 0020: Node-to-Client Server on a Unix Domain Socket

Date: 2026-12-20

Status: Proposed

Related: design issues [bloxbean/yaci#290](https://github.com/bloxbean/yaci/issues/290) and [bloxbean/yano#432](https://github.com/bloxbean/yano/issues/432).

## Context

Yaci speaks the node-to-client (N2C) protocols only as a client. A host built on Yaci, such as
Yano, cannot serve the local socket that cardano-node exposes, so tools that talk to that socket
cannot run on it. The goal of this work is to run Ogmios v7.0.0 on Yano instead of
cardano-node, with no change to Ogmios.

The scope is the calls Ogmios v7.0.0 makes for `submitTransaction`, `evaluateTransaction`,
`queryNetwork/tip`, `queryLedgerState/eraSummaries`, `queryLedgerState/protocolParameters`,
`queryLedgerState/tip`, `queryLedgerState/utxo` (by output reference only), and
`acquireMempool` / `hasTransaction` / `nextTransaction` / `sizeOfMempool` / `releaseMempool`. Ogmios also makes
calls of its own, whatever its clients ask:

- **Handshake.** It proposes N2C V17–V23 (wire `0x8000|n`) with version data `[magic, false]`.
  A refusal stops Ogmios.
- **Health loop.** Local chain sync `FindIntersect [Origin]`, which must be answered with
  `IntersectFound`, then `FindIntersect [tip]`, then `RequestNext` for as long as it runs. Each
  roll event runs `Acquire VolatileTip`, `GetInterpreter` and `GetCurrentEra`.
- **Every query** is wrapped as `Acquire VolatileTip`, `GetCurrentEra`, the query, `Release`.
- **evaluateTransaction** runs `ReAcquire VolatileTip`, `GetCurrentEra` (must be Conway),
  `QueryIfCurrent GetCurrentPParams`, `GetSystemStart`, `GetInterpreter`, and
  `QueryIfCurrent GetUTxOByTxIn` over the inputs, collateral and reference inputs. Ogmios runs
  the scripts itself with the Haskell ledger, so the result is exact only if these answers are
  byte-exact. It also reads pending transactions through local tx monitor (`Acquire`, `NextTx`
  until empty, `AwaitAcquire`).
- **Chain sync** serves full blocks: a RollForward carries `tag24(bstr([eraIdx, block]))`, with
  up to 1000 pipelined `RequestNext`.
- **Tx monitor** `HasTx` is asked once per era (Conway, Babbage, Alonzo, Mary) for the same
  32-byte id.
- **Tx submission** `RejectTx` carries the ledger's `ApplyTxError` CBOR, which Ogmios decodes
  with the Haskell ledger decoders.

The queries this needs are `GetSystemStart`, `GetChainBlockNo`, `GetChainPoint`,
`QueryHardFork GetCurrentEra`, `QueryHardFork GetInterpreter`, and, under `QueryIfCurrent` for
Conway, `GetLedgerTip`, `GetCurrentPParams` and `GetUTxOByTxIn`. `GetUTxOByAddress` is added for
completeness; Ogmios does not call it for these methods.

What Yaci has today (`next` at c6c1f43e):

- `NodeServer` binds TCP only (`NioServerSocketChannel`), and `NodeServerSession.createAgents()`
  builds the N2N agent set (chain sync, block fetch, tx submission, keep-alive, plus whatever
  app-layer `AgentFactory`s the host registers); there is no way to pass an N2C agent set. Sessions
  are kept in a static map on `NodeServer`, and `MiniProtoServerInboundHandler` removes a closed
  channel through the static `NodeServer.removeSession`.
- `NodeServerSession` installs `IdleStateHandler(0, 0, 600)`, which closes a connection after 10
  minutes without traffic. cardano-node never closes an idle local connection.
- In the server role, `HandshakeAgent.prepareConfirmMessage` casts the proposed and supported
  version data to `N2NVersionData`. Against an N2C version table, an N2C proposal throws
  `ClassCastException`. A version whose magic differs is dropped from the candidate list, so a
  wrong magic is answered with a version mismatch, not a refusal.
- `AcceptVersionSerializer.serializeDI` writes N2C version data as `[magic]`, without `query`
  (`//TODO N2C`).
- After the handshake, the server session tells its connection listener the accepted version,
  but not its agents. A server agent cannot tell V17–V19 (QueryVersion2) from V20+
  (QueryVersion3).
- The four N2C protocols (chain sync 5, tx submission 6, state query 7, tx monitor 9) have
  client agents only. Their serializers mostly cover only the client direction; the local state
  query serializers carry `//TODO -- deserializeDI() is not required now as it's done in
  Server`.
- There is no server-side query decoder and no result encoder.
- `LocalRollForwardSerializer.serializeDI` (marked `//TODO -- Need tests`) re-encodes the block
  from its parsed `Block` object. It cannot write the stored block bytes unchanged.
- The client has no query classes for `GetCurrentEra`, `GetInterpreter`, `GetLedgerTip` or
  `GetUTxOByTxIn`.

## Decision

### D1: `LocalNodeServer` on a Unix domain socket

A new `LocalNodeServer` binds a server domain socket at a given path. The channel follows the
OS, as `UnixSocketNodeClient` does: `KQueueServerDomainSocketChannel` on macOS,
`EpollServerDomainSocketChannel` otherwise. It reuses the existing server pipeline
(`NodeServerSession`, mux and demux, `HandshakeAgent` in the server role) with an N2C version
table and an N2C agent set. `NodeServer` and its N2N behaviour are unchanged.

```java
public LocalNodeServer(Path socketPath, long networkMagic, N2CProviders providers)
public LocalNodeServer(Path socketPath, long networkMagic, Supplier<List<Agent<?>>> agentsPerConnection)
void start();            // returns once bound
void shutdown();         // closes sessions, unlinks the socket file
int activeConnections();
```

- **Socket ownership.** Both native Netty transports remove the bind pathname on close.
  Bind inside a private temporary directory in the socket parent and publish the socket
  with a hard link. This requires a local filesystem supporting hard links and enough
  space in the Unix socket path for the private name. Use a service-owned directory.
  Shutdown checks the device and inode without following links before unlinking the
  public path. A file or listener that has replaced the original socket stays in place.
- **Stale socket file.** If a host crashed, its socket file is left at the path. `start()`
  removes it only if the path is a socket (`isOther()`, without following links) and a connect
  attempt is refused. A regular file or directory at the path is never deleted, and the socket of
  a live server is never replaced: `start()` throws `IllegalStateException` naming the path.
- **Failed bind.** Any bind failure (for example a missing parent directory) releases both event
  loop groups, whose threads are not daemons, and is thrown as `IllegalStateException` with the
  bind's error as its cause.
- **No idle timeout.** N2C sessions install no `IdleStateHandler`. The new session constructor
  takes an `idleTimeout` flag; the N2N constructors keep today's 600 s handler.
- **Per-server state.** A session reports its close through an `onClose` callback instead of the
  static `NodeServer.removeSession`, so two servers in one JVM do not share sessions.

### D2: One connection carries all four local protocols

Ogmios registers all four local mini-protocols on every connection, so every N2C connection
gets a server agent for each provider the host supplies (all four for Ogmios), built per
connection from `N2CProviders`:

- `LocalChainSyncServerAgent` (protocol 5)
- `LocalTxSubmissionServerAgent` (protocol 6)
- `LocalStateQueryServerAgent` (protocol 7)
- `LocalTxMonitorServerAgent` (protocol 9)

`NodeServerSession` gains a constructor that takes the agent list:
`NodeServerSession(Channel, VersionTable, List<Agent<?>> agents, boolean idleTimeout,
Consumer<Channel> onClose)`. After `AcceptVersion`, every agent of a session gets
`setProtocolVersion(acceptVersion)`, so the query codec can follow the negotiated version.

On an N2C session, a segment for a protocol that no agent serves (its provider was left out, or
its agent has reached `Done`) closes the connection with a WARN: nothing would ever answer it,
and the client would wait forever. The N2N session keeps logging it only. Connects, disconnects
and session closes of N2C sessions are logged at DEBUG, because Ogmios opens two connections per
request; a write that fails because the peer has gone (inactive channel, closed channel, broken
pipe, connection reset) is logged at DEBUG instead of ERROR, for N2N too. Other write failures
stay ERROR.

### D3: The host answers through provider interfaces

Yaci owns the transport and the protocols. The answers come from interfaces the host
implements:

```java
record N2CProviders(ChainState chain, LocalStateProvider state,
                    LocalTxSubmissionProvider txSubmission,
                    LocalTxMonitorProvider txMonitor, Executor providerExecutor)

new LocalNodeServer(Path socketPath, long networkMagic, N2CProviders providers)
new LocalChainSyncServerAgent(ChainState chainState)
new LocalStateQueryServerAgent(LocalStateProvider provider, Executor executor)
new LocalTxSubmissionServerAgent(LocalTxSubmissionProvider provider, Executor executor)
new LocalTxMonitorServerAgent(LocalTxMonitorProvider provider, Executor executor)
```

A null provider leaves its protocol out; `providerExecutor` is required.

- **Chain sync** uses the existing `ChainState`, which Yano already implements for its N2N
  server. `LocalChainSyncServerAgent(ChainState chainState)` follows `ChainSyncServerAgent`
  (intersection, pipelining, the rollback rule of ADR 0015) with full blocks instead of headers.
  Blocks are sent as stored: `LocalRollForward.ofRawBlock(byte[] wrappedBlock, Tip tip)` takes the
  era-wrapped block `[era, block]` as block-fetch stores it and writes
  `[2, tag24(bstr(wrappedBlock)), tip]`, with the block bytes copied unchanged inside the tag. If the next block's body is no
  longer stored (pruned), the agent logs the point and closes the connection instead of waiting.
- **State query.**

  ```java
  sealed interface AcquireTarget permits VolatileTip, ImmutableTip, SpecificPoint
  interface LocalStateProvider { AcquireResult acquire(AcquireTarget target); }
  sealed interface AcquireResult permits Acquired /* (LedgerSnapshot) */, Failure /* (MsgFailure.Reason) */
  interface LedgerSnapshot extends AutoCloseable {
      Point point(); OptionalLong blockNo(); SystemStartResult systemStart(); Era currentEra();
      List<EraSummary> interpreter(); ProtocolParamUpdate currentPParams();
      Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in);
      Map<TransactionInput, byte[]> utxoByAddress(Set<byte[]> addrs);
  }
  ```

  A snapshot is fixed at the acquired point and is closed on `Release`, on `ReAcquire` and when
  the connection closes. A close that comes while a query is still running on the snapshot is
  deferred until that query returns, so a database-backed snapshot is never closed under a read.
  UTxO outputs are raw CBOR, so a host that keeps the original output bytes can return them
  unchanged. `utxoByAddress` receives a `SortedSet<byte[]>` ordered by content, so membership is
  by the address bytes; a host must not copy it into a `HashSet`.
- **Tx submission.**
  `interface LocalTxSubmissionProvider { SubmitResult submit(int eraIndex, byte[] txCbor); }`,
  with `SubmitResult` either `Accepted` or `Rejected(int eraIndex, byte[] eraErrorCbor)`. The host
  supplies the era's error CBOR; Yaci writes `MsgRejectTx` as `[2, [[eraIdx, eraErr]]]`, the
  hard-fork `ApplyTxErr` envelope around the era's error exactly as cardano-node 11.0.1 sent it
  in the recording, with the error bytes spliced in unchanged.
- **Tx monitor.**
  `interface LocalTxMonitorProvider { MempoolSnapshot current();
  CompletableFuture<MempoolSnapshot> changedAfter(long version); }`, with
  `record MempoolSnapshot(long slot, long version, List<MempoolTx> txs, long capacityBytes,
  long sizeBytes)` and `record MempoolTx(int eraIndex, byte[] txId, byte[] txCbor)`.
  `AwaitAcquire` waits on `changedAfter` without holding a thread. `HasTx` matches the 32-byte id
  only, whatever era the client asked in.

Every state-query, tx-submission and tx-monitor provider call runs on `providerExecutor`, never
on the Netty event loop. The reply is written from the channel's event loop, the way
`ChainSyncServerAgent` reposts its sends. A slow UTxO lookup on one connection then does not
delay other connections on the same loop, including Ogmios's health connection.

Chain sync is the exception. `LocalChainSyncServerAgent` reads `ChainState` (`hasPoint`,
`findNextBlock`, `getBlock`, the tip) on the connection's event loop. Unlike the N2N
`ChainSyncServerAgent`, it does not read on the thread that calls
`LocalNodeServer.notifyNewDataAvailable()`: that call only posts to each connection's event
loop, so the host may make it while holding a lock its chain reads need. A `ChainState` served
over N2C must be fast and non-blocking (an in-memory or local-store read). Moving these reads to
the executor is left as a follow-up.

The native-image `reflect-config.json` gains `KQueueServerDomainSocketChannel` and
`EpollServerDomainSocketChannel`, which Netty creates reflectively.

### D4: The server query codec is the inverse of the client codec

- `ServerQueryDecoder.decode(DataItem query, AcceptVersion v)` returns a `ServerQuery`, a sealed
  interface with one record per query in scope (era-scoped queries carry their `Era`). It throws
  `UnknownQueryException` for anything else.
- `QueryResultEncoder.encodeBytes(ServerQuery q, LedgerSnapshot s, AcceptVersion v)` returns the
  result's CBOR bytes as they go into `MsgResult`. An era-scoped query for an era other than
  `s.currentEra()` gets the `QueryIfCurrent` era-mismatch answer.
- `ConwayPParamsEncoder` encodes `ProtocolParamUpdate` in the ledger's Conway CBOR, including
  cost-model key order. For Dijkstra the first 31 fields are identical in layout.
  Append update keys 34 through 56 in order. The Peras bootstrap round uses an empty
  or one-element list, while the maximum pledge leverage uses null or a rational.
  The client reads the same 54 fields. Two cardano-node 11.3.0 responses in
  `core/src/test/resources/n2c/golden/node-11.3.0-dijkstra` pin the encoding over a live socket.
- The CLI bundled with cardano-node 11.3.0 first sends `GetGenesisConfig`.
  Providers serving the CLI supply the network's unwrapped Shelley genesis CBOR via
  `LedgerSnapshot.genesisConfig(n2cVersion)`. V23 uses 15 fields and V24 uses 16.
  Providers that omit it retain the unsupported-query behaviour.
- The four missing client queries are added first (`CurrentEraQuery`, `InterpreterQuery`,
  `LedgerTipQuery`, `UtxoByTxInQuery`), so every server decoder and encoder has a client
  counterpart to round-trip against. The serializers gain their server-direction halves.
- `GetUTxOByTxIn` decodes its input set with or without CBOR tag 258 and with duplicates, omits
  unknown inputs, and orders result keys as cardano-node does.
- An unknown query closes the connection and is logged with its bytes. cardano-node does the
  same; there is no soft error in the protocol. A query before `Acquire` is a protocol violation
  and also closes the connection.

### D5: Handshake fixes for the server role

- `HandshakeAgent` in the server role picks the highest common version first, then checks the
  magic, and builds the accepted version data by its type: `N2NVersionData` as today,
  `N2CVersionData` with the client's `query` flag echoed.
- A magic mismatch on a common version is answered with `Refuse(ReasonRefused(version, …))`, not
  a version mismatch. No common version is still `ReasonVersionMismatch`.
- A proposal with `query = true` is answered with the version table in a new `MsgQueryReply`
  message (tag 3), and the server closes the connection, as cardano-node does.
- `AcceptVersionSerializer` writes N2C version data as `[magic, query]` (a bare magic for
  `OldN2CVersionData`) and reads it back as `N2CVersionData`.
- `N2CVersionTableConstant.v17ToV24(long networkMagic)` offers V17 through V24,
  each `N2CVersionData(magic, false)`.
- The `System.out.println` in `prepareConfirmMessage` is removed.

### D6: Golden transcripts are the conformance corpus

A recording proxy between Ogmios v7.0.0 and cardano-node 11.0.1 on preview logs every mux segment
in both directions while the calls in scope are made, including the health loop, an evaluation,
a rejected submission and a mempool session. The transcript is committed under
`core/src/test/resources/n2c/golden/node-11.0.1-preview/` with a README (capture date, tip, image
digests, which connection is which call), and tests read it through a small `N2cTranscript`
utility that pairs requests with responses per connection and protocol.

Every result encoder, the handshake reply, the `RollForward` and the `RejectTx` envelope are
tested against the bytes cardano-node sent. Decoding a result and encoding it again must give the
same bytes. `GetUTxOByAddress` has no golden and is tested by round trip with
`UtxoByAddressQuery`.

## Alternatives considered

- **Add a domain-socket mode to `NodeServer`.** `NodeServer` is shaped around TCP and the N2N
  agent set, and its sessions are static. A separate class keeps N2N behaviour untouched and
  leaves the N2C surface small enough to review on its own.
- **One combined provider interface.** Simpler to wire, but a host that only wants chain sync and
  state queries would have to stub submission and mempool. Separate interfaces also let a host
  back each one with a different component.
- **Encode results from parsed values only, never raw bytes.** UTxO outputs and blocks would then
  depend on Yaci re-encoding datums, scripts and multi-assets exactly as the ledger does. Raw
  bytes where the host has them are byte-exact by construction.
- **Answer unknown queries with an error result.** The protocol has no such message; Ogmios would
  fail to decode it. Closing the connection matches cardano-node.
- **Call providers on the event loop.** Simpler, but one slow lookup stalls every connection on
  that loop.
- **Hand-built test vectors.** They test what we believe the bytes are, not what cardano-node
  sends. The transcript pins the real bytes for the versions we target.

## Consequences

- A Yaci host can serve the local socket that Ogmios v7.0.0 needs for the calls in scope, with
  answers byte-identical to cardano-node 11.0.1.
- Yaci's client gains four query classes, useful without the server.
- The N2N server is unchanged apart from two internal hooks: the version is passed to agents, and
  session removal goes through a callback.
- Queries outside the scope close the connection. A tool that needs more queries extends
  `ServerQuery`, the decoder, the encoder and `LedgerSnapshot`, and adds a golden.
- The golden transcript is tied to cardano-node 11.0.1, Ogmios v7.0.0 and N2C V17–V23. A new
  ledger era or protocol version needs a new capture.
- Byte-parity of the answers depends on the host: the interpreter, protocol parameters and UTxO
  outputs the host returns must match the ledger's. Yaci checks its encoding against the
  transcript, not the host's values.

## Validation

- Unit tests per task, with the golden transcript wherever cardano-node bytes exist:
  - Handshake: Ogmios's proposal gets `AcceptVersion(V23, [magic, false])` equal to the recorded
    reply; magic mismatch refuses with a reason; no common version refuses with a mismatch;
    `query = true` gets the version table; the N2N server handshake is unchanged.
  - Transport: handshake over a real socket; agents receive the negotiated version; an N2C
    session installs no idle handler (the N2N one still does); a stale socket file is replaced; a
    regular file or a directory at the path is not deleted; a failed bind throws
    `IllegalStateException` and leaves no event-loop threads; a segment for a protocol no agent
    serves closes the connection; `shutdown()` unlinks the socket; two servers in one JVM are
    independent.
  - State query: every recorded query decodes to the expected `ServerQuery`; every recorded
    result is re-encoded byte for byte; PParams decode and encode is the identity; UTxO keys
    follow cardano-node's order; input sets decode with and without tag 258; an unknown query
    closes the connection and is logged; a provider that takes 3 s on one connection does not
    delay `GetSystemStart` on another.
  - Tx submission: the recorded `SubmitTx` reaches the provider as era 6 with the exact tx bytes;
    the `RejectTx` bytes equal the recorded ones; the provider is not called on an event-loop
    thread.
  - Tx monitor: `NextTx` until empty, `HasTx` across era indexes, `GetSizes`, and `AwaitAcquire`
    waits for a change without blocking other connections.
  - Chain sync: the `RollForward` bytes equal the recorded ones; `FindIntersect [Origin]` is
    found; the health loop; 100 pipelined requests answered in order; a fork answered with
    `RollBackward` to the fork point; a pruned next block closes the connection with a logged
    point.
- The existing yaci test suite passes.
- End to end (`OgmiosOnLocalNodeServerTest`; Linux, opt-in so a plain test run needs no Docker):
  Ogmios v7.0.0 in a container on `LocalNodeServer`, with stub providers serving the
  transcript's values (`GoldenProviders`), stays connected for the whole test, and every call the
  capture driver made except `evaluateTransaction` (whose transaction is not in the transcript)
  returns the same JSON Ogmios returned on cardano-node at capture. That includes
  `submitTransaction` of the recorded spent transaction, which gives Ogmios error 3997 "All inputs
  are spent...": cardano-node 11's mempool pre-check rejects it before the ledger would report
  `BadInputsUTxO`.
- The evidence for byte parity is the golden transcript
  (`core/src/test/resources/n2c/golden/node-11.0.1-preview/`, see its README) and the tests that
  replay it, plus the end-to-end run above.
