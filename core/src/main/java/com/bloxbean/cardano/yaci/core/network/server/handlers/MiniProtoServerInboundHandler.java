package com.bloxbean.cardano.yaci.core.network.server.handlers;

import com.bloxbean.cardano.yaci.core.network.server.NodeServerSession;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class MiniProtoServerInboundHandler extends SimpleChannelInboundHandler<Segment> {
    private final NodeServerSession session;

    public MiniProtoServerInboundHandler(NodeServerSession session) {
        this.session = session;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        // local (N2C) clients reconnect constantly, so their connects and disconnects are DEBUG
        if (session.isLocalSession()) {
            log.debug("Client connected: {}", ctx.channel().remoteAddress());
        } else {
            log.info("Client connected: {}", ctx.channel().remoteAddress());
        }
        session.getHandshakeAgent().setChannel(ctx.channel());
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Segment segment) {
        try {
            log.debug("Received segment from client: Protocol {} - Length {}", segment.getProtocol(), segment.getPayload().length);

            if (segment.getProtocol() == session.getHandshakeAgent().getProtocolId()) {
                handleHandshake(segment);
            } else if (!routeToAgent(ctx, segment)) {
                return; // the connection is being closed
            }

            ctx.flush();
        } finally {
            ReferenceCountUtil.release(segment);
        }
    }

    private void handleHandshake(Segment segment) {
        Message message = session.getHandshakeAgent().deserializeResponse(segment.getPayload());
        session.getHandshakeAgent().receiveResponse(message);

        if (!session.getHandshakeAgent().isDone() && session.getHandshakeAgent().hasAgency())
            session.getHandshakeAgent().sendNextMessage();
    }

    /**
     * Hands a mini-protocol segment to the agent serving its protocol.
     *
     * @return false when the connection was closed instead, so nothing is to be flushed
     */
    private boolean routeToAgent(ChannelHandlerContext ctx, Segment segment) {
        if (!session.isReadyForProtocolMessages()) {
            ctx.close();
            return false;
        }
        log.debug("Routing message for protocol {} to agents", segment.getProtocol());
        Agent agent = findAgent(segment.getProtocol());
        if (agent != null) {
            deliver(agent, segment);
            return true;
        }
        return handleUnservedProtocol(ctx, segment);
    }

    /** The first agent not yet done that serves {@code protocol}, or null. */
    private Agent findAgent(int protocol) {
        for (Agent agent : session.getAgents()) {
            if (log.isDebugEnabled())
                log.debug("Checking agent - protocolId: {}, isDone: {}, matches: {}",
                     agent.getProtocolId(), agent.isDone(), agent.getProtocolId() == protocol);
            if (!agent.isDone() && agent.getProtocolId() == protocol) {
                return agent;
            }
        }
        return null;
    }

    private void deliver(Agent agent, Segment segment) {
        if (log.isDebugEnabled())
            log.debug("Message matched agent with protocol {}", agent.getProtocolId());
        Message message = agent.deserializeResponse(segment.getPayload());
        if (log.isDebugEnabled())
            log.info("Deserialized message: {}", message != null ? message.getClass().getSimpleName() : "null");
        agent.receiveResponse(message);

        // **IMPORTANT**: No while loop here. Send only one message.
        // The channelWritabilityChanged handler will trigger subsequent messages for streaming.
        if (agent.hasAgency()) {
            if (log.isDebugEnabled()) {
                log.debug("Agent has agency, sending one message for protocol id: {}", agent.getProtocolId());
            }
            agent.sendNextMessage();
        } else if (log.isTraceEnabled()) {
            log.trace("Agent does not have agency for protocol {}", agent.getProtocolId());
        }
    }

    /**
     * No agent serves the segment's protocol on this connection.
     *
     * @return false when the connection was closed (a local session), true when the segment is only logged
     */
    private boolean handleUnservedProtocol(ChannelHandlerContext ctx, Segment segment) {
        if (session.isLocalSession()) {
            // nothing will ever answer, so the client would wait forever; cardano-node closes too
            log.warn("No agent serves protocol {} on this connection, closing it: {}",
                    segment.getProtocol(), ctx.channel().remoteAddress());
            ctx.close();
            return false;
        }
        log.warn("No agent found to handle protocol {}", segment.getProtocol());
        return true;
    }


    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Error processing client request", cause);
        ctx.close();
        session.close();
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (session.isReadyForProtocolMessages()) {
            for (Agent agent : session.getAgents()) {
                agent.onChannelWritabilityChanged(ctx.channel());
            }
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleStateEvent e = (IdleStateEvent) evt;
            if (e.state() == IdleState.ALL_IDLE) {
                log.warn("Connection idle for 10 minutes, closing stale connection: {}", ctx.channel().remoteAddress());
                ctx.close();
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (session.isLocalSession()) {
            log.debug("Client disconnected: {}", ctx.channel().remoteAddress());
        } else {
            log.info("Client disconnected: {}", ctx.channel().remoteAddress());
        }

        // Notify all agents about disconnection
        for (Agent agent : session.getAgents()) {
            agent.disconnected();
        }

        // Close the session and release it from whatever tracks it when the client disconnects
        session.channelClosed(ctx.channel());
    }
}
