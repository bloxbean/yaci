package com.bloxbean.cardano.yaci.core.protocol;

import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Shared plumbing of the server (responder) side of a node-to-client mini-protocol, for one connection.
 * <p>
 * Provider calls run on an {@link Executor}, never on the connection's event loop; the reply is then written from
 * the channel's event loop, where all protocol state lives (every such task runs holding the agent's monitor, as
 * {@link #receiveResponse} does). A protocol violation, a provider failure, or a reply that cannot be built or
 * encoded marks and closes the channel, and nothing is written once the connection is gone.
 */
@Slf4j
public abstract class N2CServerAgent<L extends AgentListener> extends Agent<L> {
    private final String protocolName;
    private final Executor executor;

    /** Set once the connection is gone, so a provider call completing afterwards writes nothing. */
    private boolean disconnected;

    /** @param protocolName how the protocol reads in log lines and close causes, e.g. "local tx submission" */
    protected N2CServerAgent(String protocolName, Executor executor) {
        super(false);
        this.protocolName = protocolName;
        this.executor = java.util.Objects.requireNonNull(executor, "executor");
    }

    protected final Executor executor() {
        return executor;
    }

    protected final boolean isDisconnected() {
        return disconnected;
    }

    /**
     * Runs {@code work} on the executor, then on the event loop {@code returned} (if any; on success and on failure
     * alike) followed by {@code then} with the result. A failing call closes the connection.
     */
    protected final <T> void offEventLoop(Supplier<T> work, Consumer<T> then, Runnable returned) {
        Channel channel = getChannel();
        try {
            executor.execute(() -> {
                T result;
                try {
                    result = work.get();
                } catch (RuntimeException | Error e) { // NOSONAR java:S1181 an Error from a provider must still run `returned` (it releases a deferred snapshot close) and close the connection; catching Exception alone would leave both undone and the client hanging
                    onEventLoop(channel, () -> {
                        if (returned != null) returned.run();
                        fail("a " + protocolName + " provider call failed", e);
                    });
                    return;
                }
                onEventLoop(channel, () -> {
                    if (returned != null) returned.run();
                    then.accept(result);
                });
            });
        } catch (RejectedExecutionException e) {
            if (returned != null) returned.run(); // the work never ran
            fail("the provider executor rejected the call", e);
        }
    }

    /**
     * Runs {@code task} on the connection's event loop, holding the agent's monitor, for a caller that is not itself
     * on the executor, such as a future's completion callback. Runs inline once the loop is gone. A failing task
     * closes the connection.
     */
    protected final void postToEventLoop(Runnable task) {
        onEventLoop(getChannel(), task);
    }

    private void onEventLoop(Channel channel, Runnable task) {
        Runnable locked = () -> {
            synchronized (this) {
                try {
                    task.run();
                } catch (RuntimeException | Error e) { // NOSONAR java:S1181 Netty would only log it, leaving the client waiting for a reply that never comes
                    fail("a " + protocolName + " reply could not be sent", e);
                }
            }
        };
        if (channel == null || channel.eventLoop().isShuttingDown()) {
            locked.run(); // nothing will be written; still release what the task holds
            return;
        }
        try {
            channel.eventLoop().execute(locked);
        } catch (RejectedExecutionException _) {
            locked.run();
        }
    }

    /** Moves the state as the message is sent, then writes it; called on the event loop. */
    protected final void reply(Message message) {
        if (disconnected) {
            return;
        }
        sendRequest(message);
        writeMessage(getChannel(), message, null);
    }

    protected final void violation(String what) {
        log.warn("{} protocol violation, closing the connection: {}", protocolName, what);
        close("a " + protocolName + " protocol violation: " + what);
    }

    protected final void fail(String what, Throwable cause) {
        log.error("Closing the connection: {}", what, cause);
        close(what);
    }

    protected final void close(String cause) {
        Channel channel = getChannel();
        if (channel != null) {
            LocalClose.mark(channel, cause);
            channel.close();
        }
    }

    @Override
    public synchronized void disconnected() {
        disconnected = true;
        super.disconnected();
    }
}
