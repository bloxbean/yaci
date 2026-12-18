package com.bloxbean.cardano.yaci.core.protocol.handshake;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.*;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.yaci.core.protocol.handshake.HandshkeState.Propose;

@Slf4j
public class HandshakeAgent extends Agent<HandshakeAgentListener> {

    private final VersionTable versionTable;
    // The protocol state reaches Done before processResponse validates the peer.
    private volatile boolean handshakeFinished;
    private boolean suppressConnectionInfoLog = false;

    private ProposedVersions proposedVersions;
    /** The channel whose response is being processed, while it is; else null. */
    private volatile Channel responseChannel;
    /** The version this connection's refusal dropped from the table (see {@link #getDroppedVersion()}), or null. */
    private volatile Long droppedVersion;

    public HandshakeAgent(VersionTable versionTable) {
        this(versionTable,true);
    }
    public HandshakeAgent(VersionTable versionTable, boolean isClient) {
        super(isClient);
        this.versionTable = versionTable;
        this.currentState = Propose;
    }

    @Override
    public int getProtocolId() {
        return 0;
    }

    @Override
    public Message buildNextMessage() {
        switch ((HandshkeState)currentState) {
            case Propose:
                return new ProposedVersions(versionTable); //TODO
            case Confirm:
                return prepareConfirmMessage();
            default:
                return null;
        }
    }

    private Message prepareConfirmMessage() {
        var versionDataMap = proposedVersions.getVersionTable().getVersionDataMap();

        List<Long> supportedProtocolVersions = new ArrayList<>();
        for (var entry : versionDataMap.entrySet()) {
            long proposedVersion = entry.getKey();
            if (versionTable.getVersionDataMap().containsKey(proposedVersion) &&
                versionTable.getVersionDataMap().get(proposedVersion).getNetworkMagic() ==
                entry.getValue().getNetworkMagic()) {
                supportedProtocolVersions.add(proposedVersion);
            }
        }

        if (supportedProtocolVersions.size() > 0) {
            supportedProtocolVersions.sort(Long::compareTo);
            long highestVersion = supportedProtocolVersions.get(supportedProtocolVersions.size() - 1);

            N2NVersionData requestedVersionData = (N2NVersionData) versionDataMap.get(highestVersion);
            N2NVersionData supportedVersionData = (N2NVersionData) versionTable.getVersionDataMap().get(highestVersion);

            var acceptedVersionData = new N2NVersionData(
                    requestedVersionData.getNetworkMagic(),
                    requestedVersionData.getInitiatorOnlyDiffusionMode(),
                    negotiatedPeerSharing(requestedVersionData, supportedVersionData),
                    Boolean.TRUE.equals(requestedVersionData.getQuery())
                            && Boolean.TRUE.equals(supportedVersionData.getQuery()));

            // Accept the highest version
            var acceptVersion = new AcceptVersion(highestVersion, acceptedVersionData);
            System.out.println("Accept Version constructed !!!");
            return acceptVersion;
        } else {
            var versions = proposedVersions.getVersionTable().getVersionDataMap().keySet()
                    .stream().collect(Collectors.toList());

            Reason reason = new ReasonVersionMismatch(versions);
            Refuse refuse = new Refuse(reason);

            return refuse;
        }

    }

    private int negotiatedPeerSharing(N2NVersionData requestedVersionData, N2NVersionData supportedVersionData) {
        int requested = requestedVersionData.getPeerSharing() != null ? requestedVersionData.getPeerSharing() : 0;
        int supported = supportedVersionData.getPeerSharing() != null ? supportedVersionData.getPeerSharing() : 0;
        return Math.min(requested, supported);
    }

    @Override
    public synchronized void sendRequest(Message message) {
        super.sendRequest(message);
        if (message instanceof AcceptVersion acceptVersion) {
            setProtocolVersion(acceptVersion);
            handshakeOk();
        } else if (message instanceof Refuse refuse) {
            setProtocolVersion(null);
            handshakeError(refuse.getReason());
        }
    }

    @Override
    public void processResponse(Message message) {
        if (isAppOnly() && (handshakeFinished || message == null
                || !(message instanceof ProposedVersions || message instanceof AcceptVersion
                        || message instanceof Reason || message instanceof Refuse)
                || (isClient() && message instanceof ProposedVersions))) {
            setProtocolVersion(null);
            handshakeError(new ReasonRefused(N2NVersionTableConstant.PROTOCOL_V101,
                    "Unexpected app-only handshake response"));
            return;
        }
        if (message == null) return;
        if (message instanceof ProposedVersions) {
            this.proposedVersions = (ProposedVersions) message;
        } else if (message instanceof AcceptVersion accepted) {
            if (isAppOnly()) {
                VersionData offered = versionTable.getVersionDataMap().get(accepted.getVersionNumber());
                if (!isClient() || currentState != HandshkeState.Done || offered == null
                        || !(accepted.getVersionData() instanceof N2NVersionData)
                        || offered.getNetworkMagic() != accepted.getVersionData().getNetworkMagic()) {
                    setProtocolVersion(null);
                    handshakeError(new ReasonRefused(accepted.getVersionNumber(),
                            "Unsolicited app-only version or network magic"));
                    return;
                }
            }
            if (log.isDebugEnabled() || !suppressConnectionInfoLog)
                log.info("Handshake Ok!!! {}", message);
            setProtocolVersion((AcceptVersion)message);
            handshakeOk();
        } else if (message instanceof VersionTable) {
            log.info("VersionTable received!!! {}", message);
            //TODO -- Will be implemented for N2N 11,12 / N2C 15,16 with query attribute
            throw new UnsupportedOperationException("msgQueryReply is not supported yet");
        } else {
            setProtocolVersion(null);
            //a refusal we recover from by offering lower versions is logged as a warning by the drop, not as an error
            if (!dropUndecodableVersion(message instanceof Refuse refuse ? refuse.getReason() : message))
                log.error("Handshake failed!!! {}", message);
            handshakeError(message);
        }
    }

    /**
     * A peer that knows a version but cannot decode the version data offered for it refuses the whole handshake
     * with a decode error that names the version, and does not fall back to a lower one. cardano-node 11.2.0 does so
     * for V16, whose data there carries a fifth field (perasSupport) that the Leios w49 nodes and ouroboros-network
     * main reject. The version is removed from the offered table, so the next proposal from this table, on a
     * reconnect or by another agent sharing it, offers the versions below it.
     * <p>
     * The caller's table is mutated: the drop lasts for the table's lifetime and applies to every peer that uses the
     * table, not only the one that refused. Only a version above V15 (one added on top of the base table) is
     * dropped, and only while a lower Cardano version is still offered, so a table never empties.
     */
    private boolean dropUndecodableVersion(Object reason) {
        if (!(reason instanceof ReasonHandshakeDecodeError decodeError) || !isClient() || isAppOnly())
            return false;
        long version = decodeError.getVersionNumber();
        if (version <= N2NVersionTableConstant.PROTOCOL_V15 || N2NVersionTableConstant.isAppLayerVersion(version))
            return false;
        boolean lowerOffered = versionTable.getVersionDataMap().keySet().stream()
                .anyMatch(offered -> offered < version && !N2NVersionTableConstant.isAppLayerVersion(offered));
        if (lowerOffered && versionTable.remove(version)) {
            droppedVersion = version;
            log.warn("The peer could not decode the version data of V{} ({}); it is no longer offered to this peer",
                    version, decodeError.getStr());
            return true;
        }
        return false;
    }

    /**
     * The version the peer's refusal of this handshake removed from the offered table because it could not decode
     * it, or null. The refusal is not final: a connection made now negotiates without that version.
     */
    public Long getDroppedVersion() {
        return droppedVersion;
    }

    private void handshakeOk() {
        handshakeFinished = true;
        getAgentListeners().forEach(handshakeAgentListener -> handshakeAgentListener.handshakeOk());
    }

    private void handshakeError(Message message) {
        if (message instanceof Refuse refuse) {
            handshakeError(refuse.getReason());
        } else {
            handshakeError((Reason) message);
        }
    }

    private void handshakeError(Reason reason) {
        handshakeFinished = true;
        Channel failedChannel = isAppOnly() ? getChannel() : null;
        try {
            getAgentListeners().forEach(handshakeAgentListener -> handshakeAgentListener.handshakeError(reason));
        } finally {
            if (failedChannel != null) {
                failedChannel.close();
            }
        }
    }

    /** Whether this agent negotiates the exclusive app-only capability. */
    public boolean isAppOnly() {
        return N2NVersionTableConstant.isAppOnly(versionTable);
    }

    /** A completed negotiation with a validated accepted version, rather than a refusal. */
    /** Records the channel {@code message} arrived on while it is processed: see {@link #getResponseChannel()}. */
    @Override
    public synchronized void receiveResponse(Channel source, Message message) {
        responseChannel = source;
        try {
            receiveResponse(message);
        } finally {
            responseChannel = null;
        }
    }

    /**
     * The channel whose handshake response is being processed, so a listener of {@code handshakeOk} or
     * {@code handshakeError} knows which connection the result belongs to; null outside that processing.
     */
    public Channel getResponseChannel() {
        return responseChannel;
    }

    public boolean isHandshakeSuccessful() {
        return handshakeFinished && getProtocolVersion() != null;
    }

    @Override
    public synchronized boolean isDone() {
        // A session must observe the accepted version or refusal after receiveResponse has notified its agents.
        return isAppOnly() ? handshakeFinished : currentState == HandshkeState.Done;
    }

    public void reset() {
        droppedVersion = null;
        if (isAppOnly()) {
            handshakeFinished = false;
            setProtocolVersion(null);
        }
        this.currentState = Propose;
    }

    public void setSuppressConnectionInfoLog(boolean suppressConnectionInfoLog) {
        this.suppressConnectionInfoLog = suppressConnectionInfoLog;
    }

    public boolean isSuppressConnectionInfoLog() {
        return suppressConnectionInfoLog;
    }
}
