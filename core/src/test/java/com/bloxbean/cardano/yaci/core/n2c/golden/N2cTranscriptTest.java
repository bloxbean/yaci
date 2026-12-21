package com.bloxbean.cardano.yaci.core.n2c.golden;

import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript.Exchange;
import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript.Message;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class N2cTranscriptTest {
    private static final String RESOURCE = "/n2c/golden/node-11.0.1-preview/transcript.jsonl";
    private static final int CHAIN_SYNC = 5, TX_SUBMISSION = 6, STATE_QUERY = 7, TX_MONITOR = 9;

    private final N2cTranscript transcript = N2cTranscript.load(RESOURCE);

    /** The tags of the messages a peer sends without the other side answering. */
    private static boolean needsNoReply(int proto, byte[] message) {
        int tag = message[1]; //every message is [tag, ...] with a small tag: 0x8n, 0x0t
        return switch (proto) {
            case STATE_QUERY -> tag == 5 || tag == 7;   // MsgRelease, MsgDone
            case TX_MONITOR -> tag == 0 || tag == 3;    // MsgDone, MsgRelease
            case TX_SUBMISSION -> tag == 3;             // MsgDone
            default -> false;
        };
    }

    @Test
    void everyRequestHasAResponse() {
        int checked = 0;
        for (int conn : transcript.connections()) {
            for (int proto : new int[]{TX_SUBMISSION, STATE_QUERY, TX_MONITOR}) {
                List<Exchange> exchanges = transcript.exchanges(conn, proto);
                for (int i = 0; i < exchanges.size(); i++) {
                    Exchange e = exchanges.get(i);
                    if (needsNoReply(proto, e.request())) {
                        assertThat(e.response()).as("conn %d proto %d #%d", conn, proto, i).isEmpty();
                        continue;
                    }
                    boolean last = i == exchanges.size() - 1;
                    // The connection ended while the monitor's MsgAcquire waited for the mempool to change.
                    boolean pendingAwait = proto == TX_MONITOR && last && e.request()[1] == 1
                            && i > 0 && exchanges.get(i - 1).request()[1] == 5;
                    if (pendingAwait) {
                        assertThat(e.response()).as("conn %d proto %d #%d", conn, proto, i).isEmpty();
                        continue;
                    }
                    assertThat(e.response()).as("conn %d proto %d #%d request %s", conn, proto, i,
                            HexUtil.encodeHexString(e.request())).isNotEmpty();
                    checked++;
                }
            }
        }
        assertThat(checked).isGreaterThan(50);
    }

    @Test
    void handshakeOnEveryConnectionButTheFirstIsACborArray() {
        for (int conn : transcript.connections()) {
            if (conn == 1) {
                assertThat(transcript.messages(conn, 0, true)).as("conn 1 was opened before recording").isEmpty();
                continue;
            }
            List<Message> proposals = transcript.messages(conn, 0, true);
            List<Message> replies = transcript.messages(conn, 0, false);
            assertThat(proposals).as("conn %d proposals", conn).hasSize(1);
            assertThat(replies).as("conn %d replies", conn).hasSize(1);
            assertThat(proposals.get(0).bytes()[0]).as("MsgProposeVersions is an array").isBetween((byte) 0x80, (byte) 0x9f);
            assertThat(replies.get(0).bytes()[0]).as("MsgAcceptVersion is an array").isBetween((byte) 0x80, (byte) 0x9f);
        }
    }

    @Test
    void reassemblesTheMessageCountsOfTheCapture() {
        assertThat(transcript.connections()).hasSize(19);
        assertThat(transcript.messages(1, CHAIN_SYNC, true)).hasSize(7);
        assertThat(transcript.messages(1, CHAIN_SYNC, false)).hasSize(14);
        // evaluateTransaction runs its five queries on one connection, answered one by one
        assertThat(transcript.messages(12, STATE_QUERY, true)).hasSize(9);
        assertThat(transcript.messages(12, STATE_QUERY, false)).hasSize(8);
        // the already-spent transaction: MsgSubmitTx then MsgRejectTx
        assertThat(transcript.exchanges(14, TX_SUBMISSION)).hasSize(1);
        assertThat(transcript.exchanges(14, TX_SUBMISSION).get(0).request()).hasSizeGreaterThan(9000);
    }

    @Test
    void awaitReplyAndTheRollForwardThatFollowsItAreOneExchange() {
        // Ogmios's own follower on connection 1: MsgRequestNext, MsgAwaitReply, then (later, unasked) MsgRollForward
        List<Exchange> exchanges = transcript.exchanges(1, CHAIN_SYNC);
        assertThat(exchanges).hasSize(7);
        Exchange awaiting = exchanges.stream().filter(e -> e.responses().size() == 2).findFirst().orElseThrow();
        assertThat(awaiting.request()).containsExactly(0x81, 0x00);
        assertThat(awaiting.responses().get(0)).containsExactly(0x81, 0x01);
        assertThat(awaiting.responses().get(1)[1]).isEqualTo((byte) 0x02);
        assertThat(awaiting.response()).hasSize(2 + awaiting.responses().get(1).length);
    }

    @Test
    void splitsAMessageThatSpansSegments() {
        // The capture has no such message (the largest segment is 9613 bytes), so build one: two messages of
        // different shapes, cut at every possible byte.
        byte[] a = HexUtil.decodeHexString("8201" + "5820" + "11".repeat(32));
        byte[] b = HexUtil.decodeHexString("8102");
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        whole.writeBytes(a);
        whole.writeBytes(b);
        byte[] all = whole.toByteArray();
        for (int cut = 1; cut < all.length; cut++) {
            List<byte[]> messages = N2cTranscript.split(List.of(
                    java.util.Arrays.copyOfRange(all, 0, cut), java.util.Arrays.copyOfRange(all, cut, all.length)));
            assertThat(messages).as("cut at %d", cut).hasSize(2);
            assertThat(messages.get(0)).containsExactly(a);
            assertThat(messages.get(1)).containsExactly(b);
        }
    }

    @Test
    void noMessageOfTheCaptureSpansSegments() {
        assertThat(transcript.segmentsSpanningMessages()).isZero();
    }
}
