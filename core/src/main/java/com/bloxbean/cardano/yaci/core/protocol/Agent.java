package com.bloxbean.cardano.yaci.core.protocol;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Slf4j
public abstract class Agent<T extends AgentListener> {
    protected volatile State currentState;
    private Instant instant;
    private volatile Channel channel;
    private final List<T> agentListeners = new ArrayList<>();
    private AcceptVersion acceptVersion;

    private final boolean isClient;

    public Agent(boolean isClient) {
        this.isClient = isClient;
    }

    public synchronized void setChannel(Channel channel) {
        if (this.channel != null && this.channel.isActive())
            log.warn("An active channel is already attached to this agent");

        this.channel = channel;
    }

    public synchronized void sendRequest(Message message) {
        if (currentState.hasAgency(isClient)) {
            if (log.isDebugEnabled())
                log.debug("Agency = true----------- Move to next state: agent for protocol id : " + this.getProtocolId());
            State oldState = currentState;
            currentState = currentState.nextState(message);
            if (log.isDebugEnabled())
                log.debug("Next state: " + currentState + " for protocol id: " + this.getProtocolId());
            // Log state transition for ChainSync
            if (this.getProtocolId() == 3 && log.isDebugEnabled()) {
                log.debug("Blockfetch state transition after sending {}: {} -> {}",
                        message.getClass().getSimpleName(), oldState, currentState);
            }
        }
    }

    public Message deserializeResponse(byte[] bytes) {
        return this.currentState.handleInbound(bytes);
    }

    public synchronized void receiveResponse(Message message) {
        State oldState = currentState;
        currentState = currentState.nextState(message);

        processResponse(message);
        //Notify
        getAgentListeners().forEach(agentListener -> agentListener.onStateUpdate(oldState, currentState));
    }

    /**
     * Called by the client inbound handler with the channel {@code message} arrived on. An agent that keeps
     * per-connection state matches the message against that channel's state; by default the channel is ignored.
     */
    public void receiveResponse(Channel source, Message message) {
        receiveResponse(message);
    }

    public void sendNextMessage() {
        if (this.hasAgency()) {
            Message message = this.buildNextMessage();
            if (message == null)
                return;

            // Use the same segmentation logic as writeMessage
            writeMessage(message, () -> {
                // Update state only after message is successfully sent
                this.sendRequest(message);
            });
        }
    }

    protected void writeMessage(Message message, Runnable onSuccess) {
        writeMessage(this.channel, message, onSuccess); // volatile read, captured once
    }

    /**
     * Writes {@code message} on {@code ch}, which may differ from the agent's current channel: an agent that keeps
     * per-connection state writes only on the connection that state belongs to.
     */
    protected void writeMessage(Channel ch, Message message, Runnable onSuccess) {
        if (ch == null || !ch.isActive()) {
            log.warn("Cannot write message: channel is null or inactive");
            return;
        }

        int protocolWithFlag = this.getProtocolId();
        if (log.isDebugEnabled()) {
            log.debug("Writing message for protocol id: {}, isClient: {}", protocolWithFlag, isClient);
        }
        if (!isClient) {
            protocolWithFlag |= 0x8000; // Server response flag
            if (log.isDebugEnabled()) {
                log.debug("Server mode: adding response flag - protocol {} -> {} (0x{})",
                         this.getProtocolId(), protocolWithFlag, Integer.toHexString(protocolWithFlag));
            }
        }

        // Check the base protocol ID without the response flag
        int baseProtocolId = protocolWithFlag & 0x7FFF;
        if (baseProtocolId < 0 || baseProtocolId > 199) {
            log.error("🚨 Suspicious protocol ID: {} (0x{}) (base: {} 0x{})",
                     protocolWithFlag, Integer.toHexString(protocolWithFlag),
                     baseProtocolId, Integer.toHexString(baseProtocolId));
        }

        byte[] payload = message.serialize();
        List<Segment> segments = toSegments(protocolWithFlag, payload);

        // Completing a write runs the listeners of earlier writes on the flushing thread, and onSuccess takes the agent
        // lock, so the event loop must not hold the channel lock here: writers holding the agent lock (e.g.
        // ChainSyncServerAgent.onNewDataAvailable) take the locks in the opposite order. Off the event loop Netty only
        // queues the writes, still counted against writability; the lock keeps a message's segments together there.
        List<ChannelPromise> promises = newPromises(ch, segments.size(), onSuccess);
        if (ch.eventLoop().inEventLoop()) {
            writeSegments(ch, segments, promises);
        } else {
            synchronized (ch) {
                writeSegments(ch, segments, promises);
            }
        }
    }

    private List<Segment> toSegments(int protocolWithFlag, byte[] payload) {
        final int MAX_SEGMENT_SIZE = 65535;

        // Handle large payloads with automatic segmentation
        if (payload.length <= MAX_SEGMENT_SIZE)
            return List.of(segment(protocolWithFlag, payload));

        final int totalSegments = (payload.length + MAX_SEGMENT_SIZE - 1) / MAX_SEGMENT_SIZE;
        log.info("Segmenting large message: {} bytes into {} segments", payload.length, totalSegments);

        List<Segment> segments = new ArrayList<>(totalSegments);
        for (int i = 0; i < totalSegments; i++) {
            int offset = i * MAX_SEGMENT_SIZE;
            int segmentSize = Math.min(MAX_SEGMENT_SIZE, payload.length - offset);

            byte[] segmentPayload = new byte[segmentSize];
            System.arraycopy(payload, offset, segmentPayload, 0, segmentSize);
            segments.add(segment(protocolWithFlag, segmentPayload));
        }
        return segments;
    }

    private Segment segment(int protocolWithFlag, byte[] payload) {
        return Segment.builder()
                .timestamp(calculateElapsedTime())
                .protocol(protocolWithFlag)
                .payload(payload)
                .build();
    }

    private static void writeSegments(Channel ch, List<Segment> segments, List<ChannelPromise> promises) {
        int last = segments.size() - 1;
        for (int i = 0; i < last; i++)
            ch.write(segments.get(i), promises.get(i));
        ch.writeAndFlush(segments.get(last), promises.get(last));
    }

    // Listeners are attached before the writes, so they run in write order; onSuccess runs once, after the last segment
    private List<ChannelPromise> newPromises(Channel ch, int totalSegments, Runnable onSuccess) {
        List<ChannelPromise> promises = new ArrayList<>(totalSegments);
        for (int i = 0; i < totalSegments; i++) {
            final boolean isLastSegment = (i == totalSegments - 1);
            final int segmentIndex = i;
            ChannelPromise promise = ch.newPromise();
            promise.addListener(future -> {
                if (future.isSuccess()) {
                    if (isLastSegment && onSuccess != null) {
                        onSuccess.run();
                    }
                    log.debug("Segment {}/{} sent successfully", segmentIndex + 1, totalSegments);
                } else {
                    if (peerGone(ch, future.cause())) {
                        log.debug("Failed to send segment {}/{} for protocol {}: the peer has gone ({})",
                                segmentIndex + 1, totalSegments, getProtocolId(), String.valueOf(future.cause()));
                    } else {
                        log.error("Failed to send segment {}/{} for protocol {}, closing the connection",
                                segmentIndex + 1, totalSegments, getProtocolId(), future.cause());
                    }
                    // the peer and this agent no longer agree on the protocol state; closing it lets the session's
                    // disconnect handling fail whatever waits on this message
                    LocalClose.mark(ch, "a write of protocol " + getProtocolId() + " failed");
                    ch.close();
                }
            });
            promises.add(promise);
        }
        return promises;
    }

    /** Whether a write failed only because the peer closed the connection, which is routine rather than an error. */
    private static boolean peerGone(Channel ch, Throwable cause) {
        if (!ch.isActive() || cause instanceof ClosedChannelException) {
            return true;
        }
        if (cause instanceof IOException) {
            String message = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
            return message.contains("broken pipe") || message.contains("connection reset");
        }
        return false;
    }

    private int calculateElapsedTime() {
        if (instant == null) {
            instant = Instant.now();
            return 0; // First message has 0 elapsed time
        } else {
            // Calculate elapsed time in microseconds properly
            Duration elapsed = Duration.between(instant, Instant.now());
            instant = Instant.now();
            return (int) Math.min(elapsed.toNanos() / 1000, Integer.MAX_VALUE); // Convert to microseconds, cap at max int
        }
    }


    public final boolean hasAgency() {
        return currentState.hasAgency(isClient);
    }

    protected final boolean isClient() {
        return isClient;
    }

    /**
     * Add a listener to this agent. Listeners are executed in LIFO (Last In, First Out) order.
     * <p>
     * This means that listeners added later will execute before listeners added earlier.
     * This design ensures that:
     * <ul>
     *   <li>External application listeners (added later) execute first</li>
     *   <li>Internal protocol listeners (added during initialization) execute last</li>
     *   <li>Any failure in external listeners prevents protocol advancement</li>
     *   <li>Provides fail-fast semantics for atomic block processing</li>
     * </ul>
     *
     * @param agentListener the listener to add
     */
    public final synchronized void addListener(T agentListener) {
        agentListeners.add(0, agentListener);
    }

    public final synchronized void removeListener(T agentListener) {
        agentListeners.remove(agentListener);
    }

    protected List<T> getAgentListeners() {
        return agentListeners;
    }

    /**
     * This method is called after disconnection and during connection retry failure.
     */
    public void disconnected() {
        getAgentListeners().stream().forEach(agentListener -> agentListener.onDisconnect());
    }

    /**
     * This method is called during connection start or reset
     */
    public void reset() {

    }

    public void shutdown() {

    }

    public Channel getChannel() {
        return channel;
    }

    /**
     * The remote address of this agent's connection while it is active, else null.
     */
    public java.net.SocketAddress getRemoteAddress() {
        Channel ch = this.channel;
        return ch != null && ch.isActive() ? ch.remoteAddress() : null;
    }

    /**
     * Returns true if the underlying Netty channel is non-null and currently active.
     */
    public boolean isChannelActive() {
        Channel ch = this.channel;
        return ch != null && ch.isActive();
    }

    /**
     * Accepted version during hashshake.
     * This method should not be called directly by the application. It is invoked by the NodeClient during successful
     * connection
     * @param version
     */
    public void setProtocolVersion(AcceptVersion version) {
        this.acceptVersion = version;
    }

    /**
     * The handshake on {@code source} completed with {@code version} (null if it failed). An agent that keeps
     * per-connection state applies it to that channel's state only; by default the channel is ignored.
     * Invoked by the NodeClient.
     */
    public void setProtocolVersion(Channel source, AcceptVersion version) {
        setProtocolVersion(version);
    }

    /**
     * Returns the version number accepted during handshake
     * @return version
     */
    public AcceptVersion getProtocolVersion() {
        return acceptVersion;
    }

    public State getCurrentState() {
        return currentState;
    }

    public void onChannelWritabilityChanged(Channel channel) {

    }

    /**
     * Called when new blockchain data becomes available.
     * Agents can override this method to react to new blocks, rollbacks, etc.
     * Default implementation does nothing.
     */
    public void onNewDataAvailable() {
        // Default implementation - do nothing
        // Individual agents can override this to handle new data notifications
    }

    public abstract int getProtocolId();
    public abstract boolean isDone();
    protected abstract Message buildNextMessage();
    protected abstract void processResponse(Message message);
}
