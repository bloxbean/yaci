package com.bloxbean.cardano.yaci.core.protocol.localstate;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquired;
import io.netty.channel.Channel;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LocalStateQueryAgentStateTest {

    @Test
    void stateIsAdvancedBeforeResponseArrivesDuringWrite() {
        LocalStateQueryAgent agent = new LocalStateQueryAgent();

        AtomicReference<Object> acquiredState = new AtomicReference<>();
        agent.addListener(new LocalStateQueryListener() {
            @Override
            public void acquired(Point point) {
                // This is where LocalStateQueryClient runs the queued query.
                // The state must already be Acquired.
                acquiredState.set(agent.getCurrentState());
            }
        });

        // A dynamic proxy avoids Mockito's inline mock maker (which cannot
        // instrument Netty's Channel interface on JDK 21). writeAndFlush
        // fires the reply synchronously, simulating the Netty event loop
        // processing MsgAcquired before sendNextMessage returns.
        Channel channel = (Channel) Proxy.newProxyInstance(
                Channel.class.getClassLoader(),
                new Class<?>[]{Channel.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        switch (method.getName()) {
                            case "equals":
                                return proxy == args[0];
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "toString":
                                return "ChannelProxy";
                            default:
                                return null;
                        }
                    }
                    if ("writeAndFlush".equals(method.getName())) {
                        agent.receiveResponse(new MsgAcquired());
                    }
                    return null;
                });
        agent.setChannel(channel);

        agent.acquire();
        agent.sendNextMessage();

        assertThat(acquiredState.get()).isEqualTo(LocalStateQueryState.Acquired);
        assertThat(agent.getCurrentState()).isEqualTo(LocalStateQueryState.Acquired);
    }
}
