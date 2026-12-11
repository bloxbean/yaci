package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.listener.BlockFetchAgentListenerAdapter;

import java.util.function.Supplier;

/**
 * A high level helper class to fetch blockchain data from point1 to point2. This class uses node-to-no mini protocol to fetch blocks.
 * Fetched blocks are received in an instance of {@link BlockChainDataListener}
 * <p>
 * Leios (experimental): a block that certifies an endorser block is delivered complete, with the endorser block's
 * transactions first, as {@link LeiosConfig} describes. Every other block is delivered as received. After a halt,
 * resume with {@link #restart(BlockChainDataListener)} then {@link #fetch(Point, Point)}.
 * <p>
 * Experimental: with {@link LeiosConfig#isOneConnection()} on, a range is fetched in bounded BlockFetch windows along
 * its verified header path, on one connection (ADR 0018 D4). The listener receives the same callbacks.
 */
@lombok.extern.slf4j.Slf4j
public class BlockRangeSync {
    private String host;
    private int port;
    private long protocolMagic;
    private final SyncControl<RangeClient> control;
    /** The windowed range's limits with {@link LeiosConfig#isOneConnection()} on (ADR 0018 D4); null when off. */
    private final RangeSettings rangeSettings;
    private final NodeClientConfig nodeClientConfig;

    /**
     * Construct a {@link BlockRangeSync} instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic protocol magic
     */
    public BlockRangeSync(String host, int port, long protocolMagic) {
        this(host, port, protocolMagic, LeiosConfig.defaultConfig());
    }

    /**
     * Construct a {@link BlockRangeSync} instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic protocol magic
     * @param leiosConfig Leios settings, see {@link LeiosConfig}
     */
    public BlockRangeSync(String host, int port, long protocolMagic, LeiosConfig leiosConfig) {
        this(host, port, protocolMagic, leiosConfig, NodeClientConfig.defaultConfig());
    }

    /**
     * Construct a {@link BlockRangeSync} instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic protocol magic
     * @param leiosConfig Leios settings, see {@link LeiosConfig}
     * @param nodeClientConfig how the connection is made and remade (ADR 0002)
     */
    public BlockRangeSync(String host, int port, long protocolMagic, LeiosConfig leiosConfig,
                          NodeClientConfig nodeClientConfig) {
        this(host, port, protocolMagic, leiosConfig, nodeClientConfig, CompleteBlockAssembler.BUDGET_MILLIS,
                CompleteBlockAssembler.PAUSE_MILLIS);
    }

    BlockRangeSync(String host, int port, long protocolMagic, LeiosConfig leiosConfig, long budgetMillis,
                   long pauseMillis) {
        this(host, port, protocolMagic, leiosConfig, NodeClientConfig.defaultConfig(), budgetMillis, pauseMillis);
    }

    BlockRangeSync(String host, int port, long protocolMagic, LeiosConfig leiosConfig,
                   NodeClientConfig nodeClientConfig, long budgetMillis, long pauseMillis) {
        this.host = host;
        this.port = port;
        this.protocolMagic = protocolMagic;
        this.nodeClientConfig = nodeClientConfig != null ? nodeClientConfig : NodeClientConfig.defaultConfig();
        LeiosConfig config = leiosConfig != null ? leiosConfig : LeiosConfig.defaultConfig(); //one decision, here
        this.rangeSettings = config.isOneConnection() ? RangeSettings.of(config) : null;

        EbAnnouncementCache cache = new EbAnnouncementCache();
        this.control = new SyncControl<>(config, cache,
                owner -> {
                    Supplier<PeerAddress> peer = () -> {
                        RangeClient fetcher = owner.get();
                        return fetcher != null ? fetcher.mainPeer() : new PeerAddress(host, port);
                    };
                    return new EndorserBlockResolver(peer, () -> mainMagic(owner.get()), cache,
                            new ParentBlockLookup(peer, N2NVersionTableConstant.v4AndAbove(protocolMagic)));
                },
                budgetMillis, pauseMillis, SyncControl::runOnNewThread, readAhead(config), rangeSettings != null);
    }

    /**
     * ADR 0017 D4 read-ahead, on today's path only. With {@link LeiosConfig#isOneConnection()} the start's delivery
     * queue orders delivery (ADR 0018 D2), and the range's resume position is the last block queued: the assembler
     * must hand each block on before the range asks for more, so its read-ahead pool is not used.
     */
    private static int readAhead(LeiosConfig config) {
        if (config.isOneConnection() && config.getEndorserBlockReadAhead() > 0) {
            log.warn("LeiosConfig.endorserBlockReadAhead is ignored with oneConnection on");
            return 0;
        }
        return config.getEndorserBlockReadAhead();
    }

    /** The windowed client's promotion, handshake and stall times (tests). */
    private StartConnection.Timings timings = StartConnection.Timings.DEFAULT;

    /** Tests: the windowed client's promotion, handshake and stall times, before {@link #start}. */
    void timings(StartConnection.Timings timings) {
        this.timings = timings;
    }

    /**
     * Establish the connection and start the mini-protocol
     * @param blockChainDataListener
     */
    public void start(BlockChainDataListener blockChainDataListener) {
        control.startNew(blockChainDataListener, (listener, queue) -> {
            BlockFetchAgentListenerAdapter blockfetchAgentListener = new BlockFetchAgentListenerAdapter(listener);
            if (rangeSettings != null && queue != null) //a halt stops the range's requests at once (ADR 0018 D4)
                return new WindowedRangeClient(host, port, new ConnectionPolicy(host, port, nodeClientConfig),
                        protocolMagic, rangeSettings, blockfetchAgentListener, queue,
                        listener instanceof CompleteBlockAssembler delegate ? delegate::isHalted : () -> false,
                        timings,
                        listener instanceof CompleteBlockAssembler delegate ? delegate : null);

            BlockFetcher fetcher = new BlockFetcher(host, port, N2NVersionTableConstant.v4AndAbove(protocolMagic),
                    nodeClientConfig);
            fetcher.addBlockFetchListener(blockfetchAgentListener);
            return RangeClient.of(fetcher);
        });
    }

    /**
     * Restart with a new listener
     * @param blockChainDataListener
     */
    public void restart(BlockChainDataListener blockChainDataListener) {
        start(blockChainDataListener);
    }

    /**
     * Start to fetch block
     * <p>
     * As on {@link BlockFetcher#fetch}, including from inside {@code batchDone}. Leios (experimental): with
     * {@code LeiosConfig.inlineEndorserBlockTxs} (the default), it throws {@link IllegalStateException}, before
     * anything is sent, after a halt (call {@link #restart(BlockChainDataListener)} then fetch) and while a
     * certifying block of this start waits for its endorser block. Neither happens before Dijkstra.
     * <p>
     * With {@link LeiosConfig#isOneConnection()} on, it also throws {@link IllegalStateException} while the previous
     * range is still in progress (until its {@code batchDone} or {@code noBlockFound}; calling it from inside those
     * works), and after {@link #stop()}. The range starts on the connection's event loop, so the call never waits
     * for a callback in progress.
     * @param from  from point
     * @param to  to point
     */
    public void fetch(Point from, Point to) {
        SyncControl.Start<RangeClient> start = control.current();
        if (start == null)
            throw new IllegalStateException("Please call start before fetch");

        if (start.delegate != null)
            start.delegate.checkFetch();
        start.client.fetch(from, to);
    }

    /**
     * Send keep alive message
     * @param cookie
     */
    public void sendKeepAliveMessage(int cookie) {
        control.client().sendKeepAliveMessage(cookie);
    }

    /**
     * Get the last keep alive response cookie
     * @return
     */
    public int getLastKeepAliveResponseCookie() {
        return control.client().getLastKeepAliveResponseCookie();
    }

    /**
     * Get the last keep alive response time
     * @return
     */
    public long getLastKeepAliveResponseTime() {
        return control.client().getLastKeepAliveResponseTime();
    }

    /**
     * Stop the fetcher
     */
    public void stop() {
        control.stop();
    }

    /**
     * Check if the connection is alive. False once the sync halted (Leios, see {@link LeiosConfig}).
     */
    public boolean isRunning() {
        return control.isRunning();
    }

    /**
     * With {@link LeiosConfig#isOneConnection()} on: the ranges of the current start that went to today's path (ADR
     * 0018 D4c), a metric; 0 otherwise. Package-private until the owner decides on public API.
     */
    long d4cRanges() {
        return control.client() instanceof WindowedRangeClient windowed ? windowed.d4cRanges() : 0;
    }

    /** The current start's client (tests). */
    RangeClient client() {
        return control.client();
    }

    private long mainMagic(RangeClient fetcher) {
        AcceptVersion accepted = fetcher != null ? fetcher.getAcceptedVersion() : null;
        return accepted != null && accepted.getVersionData() != null
                ? accepted.getVersionData().getNetworkMagic() : protocolMagic;
    }
}
