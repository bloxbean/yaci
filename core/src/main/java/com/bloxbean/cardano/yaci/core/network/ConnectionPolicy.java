package com.bloxbean.cardano.yaci.core.network;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;

/**
 * What {@link NodeClientConfig} decides about connecting (ADR 0002), in one place: the address candidates of a
 * connection cycle (one address, or every resolved address rotated and filtered by family), the local bind address
 * and its fallback, and whether another cycle may follow. {@link TCPNodeClient} and {@link Session} use it, and so does
 * any client that drives its own connections.
 */
public final class ConnectionPolicy {
    private final String host;
    private final int port;
    private final NodeClientConfig config;
    private final TCPNodeClient.DnsRotatingSocketAddressProvider rotating;

    public ConnectionPolicy(String host, int port, NodeClientConfig config) {
        this.host = host;
        this.port = port;
        this.config = config != null ? config : NodeClientConfig.defaultConfig();
        this.rotating = new TCPNodeClient.DnsRotatingSocketAddressProvider(host, port,
                this.config.getSocketAddressFamily());
    }

    public NodeClientConfig config() {
        return config;
    }

    /**
     * The addresses one connection cycle tries, in order. May block on DNS. With
     * {@link SocketAddressResolutionMode#STANDARD} it is the one address as {@link InetSocketAddress} resolves it,
     * possibly unresolved; with {@code DNS_ROTATING} every resolved address of the configured family, rotated.
     */
    public List<SocketAddress> candidates() {
        if (config.getSocketAddressResolutionMode() == SocketAddressResolutionMode.DNS_ROTATING)
            return rotating.get();
        return List.of(new InetSocketAddress(host, port));
    }

    /** The local address to bind, or null for an OS-assigned one. */
    public SocketAddress localBindAddress() {
        return localBindAddress(config);
    }

    static SocketAddress localBindAddress(NodeClientConfig config) {
        if (!config.hasLocalBindAddress())
            return null;
        String bindHost = config.getLocalBindHost();
        if (bindHost == null || bindHost.isBlank())
            return new InetSocketAddress(config.getLocalBindPort());
        return new InetSocketAddress(bindHost, config.getLocalBindPort());
    }

    /** True if a connect that failed with {@code failure} should be tried again without the local bind address. */
    public boolean fallsBackToEphemeral(Throwable failure) {
        if (!config.isLocalBindFallbackToEphemeral())
            return false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException)
                return true;
        }
        return false;
    }

    /** True if another connection cycle may follow {@code cyclesUsed} failed ones. */
    public boolean mayRetry(long cyclesUsed) {
        int max = config.getMaxRetryAttempts();
        return config.isAutoReconnect() && (max == Integer.MAX_VALUE || cyclesUsed < max);
    }
}
