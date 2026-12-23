package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionListener;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.listener.BlockFetchAgentListenerAdapter;
import com.bloxbean.cardano.yaci.helper.listener.ChainSyncListenerAdapter;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/**
 * A high level helper class to sync blockchain data from tip or from a particular point using node-to-node miniprotocol
 * and receive in a {@link BlockChainDataListener} instance.
 *
 * Enhanced with pipelining support for high-performance synchronization:
 * - Simple applications: Use existing methods for automatic header+body sync
 * - Node implementations: Use new pipelining methods for independent control
 * - Performance optimization: Configure pipelining strategies and parameters
 */
@Slf4j
public class PeerClient {
    private String host;
    private int port;
    private Point wellKnownPoint;
    private VersionTable versionTable;
    private NodeClientConfig nodeClientConfig;

    private int txMaxQueueSize;

    private AppProtocolManager appProtocolManager = new AppProtocolManager();

    private N2NPeerFetcher n2NPeerFetcher;
    private PeerLeiosDelivery delivery;

    /**
     * Construct a PeerClient instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic Protocol magic
     * @param wellKnownPoint A wellknown point
     */
    public PeerClient(String host, int port, long protocolMagic, Point wellKnownPoint) {
        this(host, port, wellKnownPoint, N2NVersionTableConstant.v11AndAbove(protocolMagic));
    }

    /**
     * Construct a PeerClient instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param protocolMagic Protocol magic
     * @param wellKnownPoint A wellknown point
     * @param nodeClientConfig connection configuration
     */
    public PeerClient(String host, int port, long protocolMagic, Point wellKnownPoint,
                      NodeClientConfig nodeClientConfig) {
        this(host, port, wellKnownPoint, N2NVersionTableConstant.v11AndAbove(protocolMagic), nodeClientConfig);
    }

    /**
     * Construct a PeerClient instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param wellKnownPoint A wellknown point
     * @param versionTable {@link VersionTable} instance
     */
    public PeerClient(String host, int port, Point wellKnownPoint, VersionTable versionTable) {
        this(host, port, wellKnownPoint, versionTable, NodeClientConfig.defaultConfig());
    }

    /**
     * Construct a PeerClient instance
     * @param host Cardano node host
     * @param port Cardano node port
     * @param wellKnownPoint A wellknown point
     * @param versionTable {@link VersionTable} instance
     * @param nodeClientConfig connection configuration
     */
    public PeerClient(String host, int port, Point wellKnownPoint, VersionTable versionTable,
                      NodeClientConfig nodeClientConfig) {
        this.host = host;
        this.port = port;
        this.wellKnownPoint = wellKnownPoint;
        this.versionTable = versionTable;
        this.nodeClientConfig = nodeClientConfig != null ? nodeClientConfig : NodeClientConfig.defaultConfig();
    }

    public void connect(BlockChainDataListener blockChainDataListener, TxSubmissionListener txSubmissionListener) {
        if (n2NPeerFetcher != null && n2NPeerFetcher.isRunning())
            throw new IllegalStateException("Already connected. Please call stop() before connecting again.");

        connectOnce(blockChainDataListener, txSubmissionListener);
        // 11.2 peers reject the entire four-field V16 proposal. HandshakeAgent removed
        // that version from this client's table. Retry once with a fresh supervised socket.
        if (!nodeClientConfig.isAutoReconnect() && n2NPeerFetcher.droppedV16()) {
            stop();
            connectOnce(blockChainDataListener, txSubmissionListener);
        }
    }

    private void connectOnce(BlockChainDataListener blockChainDataListener, TxSubmissionListener txSubmissionListener) {
        n2NPeerFetcher = new N2NPeerFetcher(host, port, wellKnownPoint, versionTable, nodeClientConfig, appProtocolManager);
        if (txMaxQueueSize > 0)
            n2NPeerFetcher.setTxMaxQueueSize(txMaxQueueSize);

        var lookup = blockChainDataListener.leiosParentLookup();
        if (delivery != null) delivery.close();
        delivery = lookup == null ? null : n2NPeerFetcher.enableLeiosDelivery(blockChainDataListener, lookup);
        var active = delivery;
        n2NPeerFetcher.addChainSyncListener(active == null ? new ChainSyncListenerAdapter(blockChainDataListener)
                : active.chainListener(n2NPeerFetcher::droppedV16));
        n2NPeerFetcher.addBlockFetchListener(active == null ? new BlockFetchAgentListenerAdapter(blockChainDataListener)
                : active);
        n2NPeerFetcher.addTxSubmissionListener(txSubmissionListener);

        // Add a keep alive thread listener to send periodic keep alive messages
        n2NPeerFetcher.addChainSyncListener(new ChainSyncListenerAdapter(new KeepAliveThreadListener()));

        try {
            n2NPeerFetcher.start();
        } catch (RuntimeException | Error e) {
            if (active != null) active.close();
            throw e;
        }
    }

//    private void initializeAgentAndStart(Point point, BlockChainDataListener blockChainDataListener,
//                                         TxSubmissionListener txSubmissionListener) {
//        n2NPeerFetcher = new N2NPeerFetcher(host, port, point, versionTable);
//
//        BlockFetchAgentListenerAdapter blockfetchAgentListener = new BlockFetchAgentListenerAdapter(blockChainDataListener);
//        ChainSyncListenerAdapter chainSyncAgentListener = new ChainSyncListenerAdapter(blockChainDataListener);
//        n2NPeerFetcher.addChainSyncListener(chainSyncAgentListener);
//        n2NPeerFetcher.addBlockFetchListener(blockfetchAgentListener);
//        n2NPeerFetcher.addTxSubmissionListener(txSubmissionListener);
//
//        n2NPeerFetcher.start();
//    }

    public void fetch(Point from, Point to) {
        if (delivery != null) delivery.beginRange();
        try {
            n2NPeerFetcher.fetch(from, to);
        } catch (RuntimeException | Error failure) {
            if (delivery != null) delivery.close();
            throw failure;
        }
    }

    public void startSync(Point from) {
        startSync(from, false);
    }

    public void startSync(Point from, boolean isPipelined) {
        if (delivery != null) throw new IllegalStateException("Use startHeaderSync and fetch for a Leios peer");
        n2NPeerFetcher.startSync(from, isPipelined);
    }

    public void startHeaderSync(Point from) {
        n2NPeerFetcher.startChainSyncOnly(from, false);
    }

    public void startHeaderSync(Point from, boolean isPipelined) {
        n2NPeerFetcher.startChainSyncOnly(from, isPipelined);
    }

    public Optional<Tip> getLatestTip() {
        return n2NPeerFetcher.getLatestTip();
    }

    /**
     * Send keep alive message
     * @param cookie
     */
    public void sendKeepAliveMessage(int cookie) {
        if (n2NPeerFetcher.isRunning())
            n2NPeerFetcher.sendKeepAliveMessage(cookie);
    }

    /**
     * Get the last keep alive response cookie
     * @return
     */
    public int getLastKeepAliveResponseCookie() {
        return n2NPeerFetcher.getLastKeepAliveResponseCookie();
    }

    /**
     * Get the last keep alive response time
     * @return
     */
    public long getLastKeepAliveResponseTime() {
        return n2NPeerFetcher.getLastKeepAliveResponseTime();
    }

    public Optional<AcceptVersion> getProtocolVersion() {
        return n2NPeerFetcher != null
                ? n2NPeerFetcher.getProtocolVersion()
                : Optional.empty();
    }

    /**
     * Stop the fetcher
     */
    public void stop() {
        if (delivery != null) delivery.close();
        n2NPeerFetcher.shutdown();
    }

    /**
     * Check if the connection is alive
     */
    public boolean isRunning() {
        return n2NPeerFetcher.isRunning();
    }

    public void addTxSubmissionListener(TxSubmissionListener txSubmissionListener) {
        if (this.isRunning())
            throw new IllegalStateException("Listener can be added only before start() call");

        if (txSubmissionListener != null)
            n2NPeerFetcher.addTxSubmissionListener(txSubmissionListener);
    }

    public void submitTxBytes(String txHash, byte[] txBytes, TxBodyType txBodyType) {
        n2NPeerFetcher.submitTxBytes(txHash, txBytes, txBodyType);
    }

    /**
     * Set the maximum queue size for TxSubmissionAgent. Must be called before connect().
     * @param txMaxQueueSize max queue size
     */
    public void setTxMaxQueueSize(int txMaxQueueSize) {
        this.txMaxQueueSize = txMaxQueueSize;
        if (n2NPeerFetcher != null)
            n2NPeerFetcher.setTxMaxQueueSize(txMaxQueueSize);
    }

    public void enableTxSubmission() {
        n2NPeerFetcher.enableTxSubmission();
    }

    public void enableAppMsg() {
        if (n2NPeerFetcher != null)
            throw new IllegalStateException("App message protocol must be enabled before connect()");

        this.versionTable = N2NVersionTableConstant.withAppLayer(versionTable);
        appProtocolManager.enableAppMsg();
    }

    /**
     * Enable the app message protocol with a specific transport config
     * (chain-ids, size/TTL limits). Must be called before connect().
     */
    public void enableAppMsg(com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig appMsgConfig) {
        if (n2NPeerFetcher != null)
            throw new IllegalStateException("App message protocol must be enabled before connect()");

        // Replacing the manager must not silently drop an already-enabled
        // app-chain sync protocol — the AGENT INSTANCE is carried over, so
        // listeners/references obtained via getAppChainSyncAgent() before this
        // call stay valid (true call-order independence).
        var existingSyncAgent = appProtocolManager.isAppChainSyncEnabled()
                ? appProtocolManager.getAppChainSyncAgent() : null;
        this.appProtocolManager = new AppProtocolManager(appMsgConfig);
        this.versionTable = N2NVersionTableConstant.withAppLayer(versionTable);
        appProtocolManager.enableAppMsg();
        appProtocolManager.adoptAppChainSyncAgent(existingSyncAgent);
    }

    /**
     * Enable the app-chain sync protocol (103, finalized app-block range
     * fetch). Must be called before connect(). The agent is request-driven:
     * nothing is sent until {@code getAppProtocolManager()
     * .getAppChainSyncAgent().requestRange(...)} is invoked, and callers
     * should gate requests on the manager's {@code isAppLayerNegotiated()}.
     */
    public void enableAppChainSync() {
        if (n2NPeerFetcher != null)
            throw new IllegalStateException("App chain sync protocol must be enabled before connect()");

        this.versionTable = N2NVersionTableConstant.withAppLayer(versionTable);
        appProtocolManager.enableAppChainSync();
    }

    /**
     * Get the app protocol manager for this peer connection.
     * Available before and after connect().
     */
    public AppProtocolManager getAppProtocolManager() {
        return appProtocolManager;
    }

    // ========================================
    // PAUSE/RESUME CONTROL API
    // ========================================

    /**
     * Pause ChainSync protocol - headers will stop being processed
     */
    public void pauseChainSync() {
        if (n2NPeerFetcher != null) {
            n2NPeerFetcher.pauseChainSync();
        }
    }

    /**
     * Resume ChainSync protocol - headers will continue being processed
     */
    public void resumeChainSync() {
        if (n2NPeerFetcher != null) {
            n2NPeerFetcher.resumeChainSync();
        }
    }

    /**
     * Pause BlockFetch protocol - bodies will stop being processed
     */
    public void pauseBlockFetch() {
        if (n2NPeerFetcher != null) {
            n2NPeerFetcher.pauseBlockFetch();
        }
    }

    /**
     * Resume BlockFetch protocol - bodies will continue being processed
     */
    public void resumeBlockFetch() {
        if (n2NPeerFetcher != null) {
            n2NPeerFetcher.resumeBlockFetch();
        }
    }

    /**
     * Check if ChainSync is currently paused
     */
    public boolean isChainSyncPaused() {
        return n2NPeerFetcher != null && n2NPeerFetcher.isChainSyncPaused();
    }

    /**
     * Check if BlockFetch is currently paused
     */
    public boolean isBlockFetchPaused() {
        return n2NPeerFetcher != null && n2NPeerFetcher.isBlockFetchPaused();
    }

    class KeepAliveThreadListener implements BlockChainDataListener {
        private Thread keepAliveThread;

        @Override
        public void intersactFound(Tip tip, Point point) {
            if (keepAliveThread == null || !keepAliveThread.isAlive()) {
                if (!n2NPeerFetcher.isRunning())
                    return;
                log.info("Starting keep alive thread for peer: " + host + ":" + port);
                keepAliveThread = Thread.ofVirtual().unstarted(() -> {
                    int interval = 10000; // 10 seconds
                    while (true) {

                        if (!n2NPeerFetcher.isRunning()) {
                            log.info("Keep alive thread stopping as peer is not running anymore: " + host + ":" + port);
                            break;
                        }

                        try {
                            Thread.sleep(interval);
                            int randomNo = getRandomNumber(0, 60000);

                            if (log.isDebugEnabled()) {
                                log.debug("Last keep alive response cookie: " + n2NPeerFetcher.getLastKeepAliveResponseCookie());
                                log.debug("Sending keep alive : " + randomNo);
                            }

                            n2NPeerFetcher.sendKeepAliveMessage(randomNo);

                        } catch (InterruptedException e) {
                            log.info("Keep alive thread interrupted");
                            break;
                        }
                    }
                });
                keepAliveThread.start();
            }
        }

        @Override
        public void onDisconnect() {
            try {
                if (keepAliveThread != null && keepAliveThread.isAlive()) {
                    keepAliveThread.interrupt();
                    log.info("Stopping keep alive thread for peer: " + host + ":" + port);
                }
            } catch (Exception e) {
                log.error("Error stopping keep alive thread", e);
            }
        }

        private int getRandomNumber(int min, int max) {
            return (int) ((Math.random() * (max - min)) + min);
        }
    }

}
