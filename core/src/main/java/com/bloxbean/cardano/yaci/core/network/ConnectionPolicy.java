package com.bloxbean.cardano.yaci.core.network;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.function.Supplier;

/**
 * What {@link NodeClientConfig} decides about connecting (ADR 0002), in one place: the address candidates of a
 * connection cycle (one address, or every resolved address rotated and filtered by family), the local bind address
 * and its fallback, and whether another cycle may follow. A client that drives its own connections uses it.
 * {@link Session} shares the local-bind rules ({@link #localBindAddress(NodeClientConfig)},
 * {@link #fallsBackToEphemeral(NodeClientConfig, Throwable)}). Its retry rule stays its own: there a deliberate end
 * ({@code disableReconnection}) also stops retrying, and {@link #mayRetry} has no such state. {@link TCPNodeClient}
 * keeps its own rotating provider, so a config that changes after construction behaves as before.
 */
public final class ConnectionPolicy {
    private final String host;
    private final int port;
    private final NodeClientConfig config;
    private final TCPNodeClient.DnsRotatingSocketAddressProvider rotating;
    private final Supplier<List<SocketAddress>> given;

    public ConnectionPolicy(String host, int port, NodeClientConfig config) {
        this.host = host;
        this.port = port;
        this.config = config != null ? config : NodeClientConfig.defaultConfig();
        this.rotating = new TCPNodeClient.DnsRotatingSocketAddressProvider(host, port,
                this.config.getSocketAddressFamily());
        this.given = null;
    }

    /** A policy whose cycles try the candidates {@code candidates} gives (a peer list), with the config's rules. */
    public ConnectionPolicy(Supplier<List<SocketAddress>> candidates, NodeClientConfig config) {
        this.host = null;
        this.port = 0;
        this.config = config != null ? config : NodeClientConfig.defaultConfig();
        this.rotating = null;
        this.given = candidates;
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
        if (given != null)
            return given.get();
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
        return fallsBackToEphemeral(config, failure);
    }

    static boolean fallsBackToEphemeral(NodeClientConfig config, Throwable failure) {
        if (!config.isLocalBindFallbackToEphemeral())
            return false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException)
                return true;
        }
        return false;
    }

    /**
     * Checks what can be checked before connecting: a local bind port outside 0..65535 is a configuration error, never
     * worth a retry.
     *
     * @throws IllegalArgumentException if the configuration cannot work
     */
    public void validate() {
        int localPort = config.getLocalBindPort();
        if (localPort < 0 || localPort > 65_535)
            throw new IllegalArgumentException("localBindPort out of range: " + localPort);
    }

    /** True if another connection cycle may follow {@code cyclesUsed} failed ones. */
    public boolean mayRetry(long cyclesUsed) {
        int max = config.getMaxRetryAttempts();
        return config.isAutoReconnect() && (max == Integer.MAX_VALUE || cyclesUsed < max);
    }
}
