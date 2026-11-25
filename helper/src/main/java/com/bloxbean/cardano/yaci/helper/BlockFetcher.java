package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.helper.api.Fetcher;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Consumer;

/**
 * Use this fetcher to fetch blocks from Point-1 to Point-2 from a remote Cardano node using Node-to-node protocol.
 * There are two ways to receive blocks fetched by this fetcher
 * <p>
 * 1. through a consumer function passed to {@link #start(Consumer)},
 * <br>
 * 2. by attaching a {@link BlockfetchAgentListener} through {@link #addBlockFetchListener(BlockfetchAgentListener)}
 * </p>
 * <br>
 * <b>Note:</b> This fetcher can only return Shelley / Post-Shelley era blocks for now
 * <p>
 * Blocks are delivered as received: a Leios block that certifies an endorser block comes without the endorser block's
 * transactions. {@link BlockRangeSync} delivers such blocks complete.
 * </p>
 * <p></p>
 * <p>
 * Example: Fetch block from point-1 to point-2 and receive blocks in a {@link Consumer} function
 * </p>
 *
 * <pre>
 * {@code
 * BlockFetcher blockFetcher = new BlockFetcher(node, nodePort, Constants.MAINNET_PROTOCOL_MAGIC);
 * blockFetcher.start(block -> {
 *    //process block
 * });
 *
 * Point from = new Point(70895877, "094de3242c9cc6504851c9ca1f109c379840364bb6a1a941353c87cf1f22cf06");
 * Point to = new Point(70896002, "1f58983e784ff3eabd9bdb97808402086baffbf51742a120d3635df867c16ad9");
 * blockFetcher.fetch(from, to);
 *
 * blockFetcher.shutdown();
 *  }
 * </pre>
 */
@Slf4j
public class BlockFetcher implements Fetcher<Block> {
    private String host;
    private int port;
    private final PeerAddress.Tracker mainPeer;
    private VersionTable versionTable;
    private HandshakeAgent handshakeAgent;
    private KeepAliveAgent keepAliveAgent;
    private BlockfetchAgent blockfetchAgent;
    private TCPNodeClient n2nClient;

    private int lastKeepAliveResponseCookie = 0;
    private long lastKeepAliveResponseTime = 0;

    /**
     * Constructor to create BlockFetcher instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic Protocol Magic
     */
    public BlockFetcher(String host, int port, long protocolMagic) {
        this(host, port, N2NVersionTableConstant.v4AndAbove(protocolMagic));
    }

    /**
     * Constructor to create BlockFetcher instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param versionTable VersionTable for N2N protocol
     */
    public BlockFetcher(String host, int port, VersionTable versionTable) {
        this(host, port, versionTable, new Agent[0]);
    }

    /**
     * @param extraAgents more mini-protocols on the same connection ({@link WindowedBlockFetcher}'s ChainSync)
     */
    BlockFetcher(String host, int port, VersionTable versionTable, Agent<?>... extraAgents) {
        this.host = host;
        this.port = port;
        this.mainPeer = new PeerAddress.Tracker(host, port);
        this.versionTable = versionTable;
        init(extraAgents);
    }

    private void init(Agent<?>[] extraAgents) {
        handshakeAgent = new HandshakeAgent(versionTable);
        keepAliveAgent = new KeepAliveAgent();
        blockfetchAgent = new BlockfetchAgent();
        Agent<?>[] agents = new Agent<?>[2 + extraAgents.length];
        agents[0] = keepAliveAgent;
        agents[1] = blockfetchAgent;
        System.arraycopy(extraAgents, 0, agents, 2, extraAgents.length);
        n2nClient = new TCPNodeClient(host, port, handshakeAgent, agents);

        handshakeAgent.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                blockfetchAgent.sendNextMessage();
                keepAliveAgent.sendKeepAlive(1234);
            }
        });

        keepAliveAgent.addListener(response -> {
            lastKeepAliveResponseCookie = response.getCookie();
            lastKeepAliveResponseTime = System.currentTimeMillis();
        });
    }

    /**
     * Invoke this method to establish the connection with remote Cardano node.
     * This method should be called only once.
     * @param receiver Consumer function to receive {@link Block}
     */
    public void start(Consumer<Block> receiver) {
        blockfetchAgent.addListener(new BlockfetchAgentListener() {
            @Override
            public void blockFound(Block block) {
                if (receiver != null)
                    receiver.accept(block);
            }
        });

        if (!n2nClient.isRunning())
            n2nClient.start();
    }

    /** Starts the connection, with no listener of its own on the BlockFetch agent ({@link WindowedBlockFetcher}). */
    void startConnection() {
        if (!n2nClient.isRunning())
            n2nClient.start();
    }

    /** Closes the connection and opens a fresh one, then returns (ADR 0018 D4c entry). Never on its event loop. */
    void restartConnection() {
        n2nClient.restartSession();
    }

    BlockfetchAgent blockfetchAgent() {
        return blockfetchAgent;
    }

    HandshakeAgent handshakeAgent() {
        return handshakeAgent;
    }

    /**
     * Invoke this method to fetch blocks
     * This method should be called after {@link #start(Consumer)}
     * @param from Start point
     * @param to End point
     */
    public void fetch(Point from, Point to) {
        if (!n2nClient.isRunning())
            throw new IllegalStateException("fetch() should be called after start()");

        blockfetchAgent.resetPoints(from, to);
        if (!blockfetchAgent.isDone())
            blockfetchAgent.sendNextMessage();
        else
            log.warn("Agent status is Done. Can't reschedule new points.");
    }

    /**
     * Add a {@link BlockfetchAgentListener} to listen different block fetch events from {@link BlockfetchAgent}
     * @param listener
     */
    public void addBlockFetchListener(BlockfetchAgentListener listener) {
        if (this.isRunning())
            throw new IllegalStateException("Listener can be added only before start() call");

        if (listener != null)
            blockfetchAgent.addListener(listener);
    }

    /**
     * Check if the agent connection is still alive
     * @return true if alive, false if not
     */
    @Override
    public boolean isRunning() {
        return n2nClient.isRunning();
    }

    /**
     * The version the handshake of this fetcher's connection accepted, or null before a handshake succeeded.
     */
    AcceptVersion getAcceptedVersion() {
        return handshakeAgent != null ? handshakeAgent.getProtocolVersion() : null;
    }

    /**
     * The address this fetcher's connection is connected to, else its configured host and port: side connections dial
     * it so they reach the same relay (ADR 0016 D4a).
     */
    PeerAddress mainPeer() {
        return mainPeer.current(handshakeAgent);
    }

    /**
     * Invoke this method to close the socket connection to node
     */
    @Override
    public void shutdown() {
        n2nClient.shutdown();
    }

    public void sendKeepAliveMessage(int cookie) {
        if (n2nClient.isRunning())
            keepAliveAgent.sendKeepAlive(cookie);
    }

    /**
     * Get the last keep alive response cookie
     * @return
     */
    public int getLastKeepAliveResponseCookie() {
        return lastKeepAliveResponseCookie;
    }

    /**
     * Get the last keep alive response time
     * @return
     */
    public long getLastKeepAliveResponseTime() {
        return lastKeepAliveResponseTime;
    }

}
