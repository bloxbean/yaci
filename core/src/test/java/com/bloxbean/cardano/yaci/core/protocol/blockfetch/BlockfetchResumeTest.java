package com.bloxbean.cardano.yaci.core.protocol.blockfetch;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.BatchDone;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.MsgBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.RequestRange;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.StartBatch;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.util.CborLoader;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BlockfetchResumeTest {
    private final BlockfetchAgent agent = new BlockfetchAgent();
    private final List<Point> delivered = new ArrayList<>();
    private final byte[] first = CborLoader.getHexBytes("leios/w42/block-10026.hex");
    private final byte[] last = CborLoader.getHexBytes("leios/w42/block-10027.hex");

    BlockfetchResumeTest() {
        agent.addListener(new BlockfetchAgentListener() {
            @Override
            public void blockFound(Block block) {
                delivered.add(point(block));
            }
        });
    }

    @Test
    void automaticResumeSkipsOnlyTheAlreadyDeliveredBoundary() {
        start(first, last);
        block(first);
        resume(first, last);
        block(first);
        block(last);
        agent.processResponse(new BatchDone());

        assertEquals(List.of(point(first), point(last)), delivered);
        assertNull(agent.buildNextMessage());
    }

    @Test
    void losingTheConnectionAgainAtTheSameBoundaryDoesNotRedeliverIt() {
        start(first, last);
        block(first);
        resume(first, last);
        block(first);
        resume(first, last);
        block(first);
        block(last);
        resume(last, last);
        block(last);
        agent.processResponse(new BatchDone());

        assertEquals(List.of(point(first), point(last)), delivered);
    }

    @Test
    void newRequestAtTheSamePointIsAnExplicitReplay() {
        start(first, last);
        block(first);
        agent.reset();
        start(first, first);
        block(first);
        agent.processResponse(new BatchDone());
        start(first, first);
        block(first);

        assertEquals(List.of(point(first), point(first), point(first)), delivered);
    }

    @Test
    void resetBeforeTheFirstDeliveryOrAChangedBoundaryDoesNotDropABlock() {
        start(first, last);
        resume(first, last);
        block(first);
        resume(first, last);
        block(last);

        assertEquals(List.of(point(first), point(last)), delivered);
    }

    @Test
    void sameHeaderInADifferentEnvelopeIsNotAnExactRepeat() {
        // Re-encode only the outer two-item CBOR array with an explicit length byte.
        byte[] different = new byte[first.length + 1];
        different[0] = (byte) 0x98;
        different[1] = 2;
        System.arraycopy(first, 1, different, 2, first.length - 1);
        assertEquals(point(first), point(different));

        start(first, last);
        block(first);
        resume(first, last);
        block(different);
        block(last);

        assertEquals(List.of(point(first), point(first), point(last)), delivered);
    }

    @Test
    void anUninterruptedBatchDoesNotFilterDuplicates() {
        start(first, last);
        block(first);
        block(first);
        block(last);

        assertEquals(List.of(point(first), point(first), point(last)), delivered);
    }

    @Test
    void ordinaryPreprodDeliveryAlsoSurvivesReconnection() {
        byte[] ordinary = CborLoader.getHexBytes("block/preprod286853.txt");
        start(ordinary, ordinary);
        block(ordinary);
        resume(ordinary, ordinary);
        block(ordinary);
        agent.processResponse(new BatchDone());

        assertEquals(List.of(point(ordinary)), delivered);
    }

    private void start(byte[] from, byte[] to) {
        agent.resetPoints(point(from), point(to));
        agent.processResponse(new StartBatch());
    }

    private void resume(byte[] from, byte[] to) {
        agent.reset();
        RequestRange request = assertInstanceOf(RequestRange.class, agent.buildNextMessage());
        assertEquals(point(from), request.getFrom());
        assertEquals(point(to), request.getTo());
        agent.processResponse(new StartBatch());
    }

    private void block(byte[] bytes) {
        agent.processResponse(new MsgBlock(bytes.clone()));
    }

    private static Point point(byte[] bytes) {
        return point(BlockSerializer.INSTANCE.deserialize(bytes));
    }

    private static Point point(Block block) {
        var header = block.getHeader().getHeaderBody();
        return new Point(header.getSlot(), header.getBlockHash());
    }
}
