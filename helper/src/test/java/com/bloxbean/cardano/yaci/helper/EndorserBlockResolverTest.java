package com.bloxbean.cardano.yaci.helper;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Tag;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.network.NodeClient;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0016 D3a and D4a against a local fake peer serving the Musashi w49 fixtures: EB {@code d0a14566…} (8,734 bytes,
 * 236 transactions), announced by block 31395 at slot 655205.
 */
class EndorserBlockResolverTest {
    static final String EB = "d0a14566ac4cb78567d19d8cb1615f080dabadd5d151d98c938701ce4927f672";

    private FakeN2NPeer peer;
    private EndorserBlockResolver resolver;
    private EbAnnouncement announcement;
    private LeiosPoint point;
    private List<byte[]> transactions;
    private Block certifying;
    private EbAnnouncementCache cache;

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeN2NPeer();
        peer.blockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.txsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
        Block announcing = BlockSerializer.INSTANCE.deserialize(FakeN2NPeer.fixture("block-31395.hex"));
        announcement = announcing.getHeader().getHeaderBody().getEbAnnouncement();
        point = new LeiosPoint(announcing.getHeader().getHeaderBody().getSlot(), HexUtil.decodeHexString(EB));
        transactions = ((MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(peer.txsReply)).getTransactions();
        certifying = BlockSerializer.INSTANCE.deserialize(FakeN2NPeer.fixture("block-31396.hex"));
        resolver = resolver(EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS);
    }

    @AfterEach
    void tearDown() throws Exception {
        resolver.close();
        peer.close();
    }

    @Test
    void fetchesTheEndorserBlockAndAllItsTransactions() throws Exception {
        peer.acceptVersion = 15; //the prototype's integer windows
        assertThat(announcement.getHash()).isEqualTo(EB);
        assertThat(point.getSlot()).isEqualTo(655205);

        List<String> fetched = complete(announcement, deadline(5_000));

        assertThat(fetched).containsExactlyElementsOf(FakeN2NPeer.txIds());
        //one request for the EB, one for all its transactions
        assertThat(peer.received(19)).extracting(FakeN2NPeer.Received::tag).containsExactly(1, 3);
        assertThat(HexUtil.encodeHexString(peer.received(19).get(1).payload())).endsWith(
                "bf001bffffffffffffffff011bffffffffffffffff021bffffffffffffffff031bfffffffffff00000ff");
    }

    @Test
    void v16UsesByteStringsForEachTransactionWindow() throws Exception {
        peer.acceptVersion = 16;
        peer.ebTransactions = transactions;
        assertThat(complete(announcement, deadline(5_000))).containsExactlyElementsOf(FakeN2NPeer.txIds());
        byte[] request = peer.received(19).get(1).payload();
        //byte for byte the request the w49 relay answered with the fixture (leios/w49/README.md)
        assertThat(HexUtil.encodeHexString(request)).isEqualTo("8303821a0009ff655820" + EB
                + "bf0048ffffffffffffffff0148ffffffffffffffff0248ffffffffffffffff0348fffffffffff00000ff");
    }

    @Test
    void theResolverReportsTheEndorserBlockTransactionsBytesAsReceivedWithTheCborFlagsOff() throws Exception {
        cache.put(certifying.getHeader().getHeaderBody().getPrevHash(), point.getSlot(), announcement);
        CompleteBlockAssembler.Completed completed = resolver.completeCounted(certifying, null, deadline(5_000));

        long received = transactions.stream().mapToLong(tx -> tx.length).sum();
        assertThat(completed.block().getTransactionBodies()).allMatch(body -> body.getCbor() == null); //flags off
        assertThat(received).isPositive();
        assertThat(completed.transactionBytes()).isEqualTo(received);
    }

    @Test
    void neitherEndorserBlockSourceKeepsACompletedBlock() {
        for (Class<?> source : List.of(EndorserBlockResolver.class, PooledEndorserBlockSource.class)) {
            assertThat(java.util.Arrays.stream(source.getDeclaredFields()).map(java.lang.reflect.Field::getType))
                    .as(source.getSimpleName() + " has no field that could hold a block")
                    .doesNotContain(Block.class, CompleteBlockAssembler.Completed.class, Object.class);
        }
    }

    @Test
    void transactionsAreRequestedInBatchesARelayEnforcingTheLimitAccepts() throws Exception {
        long limit = 20_000; //the fixture's 236 transactions need several batches
        peer.ebTransactions = transactions;
        peer.txsRequestLimit = limit;
        resolver.close();
        resolver = resolver(EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, limit);

        List<String> fetched = complete(announcement, deadline(10_000));

        assertThat(fetched).containsExactlyElementsOf(FakeN2NPeer.txIds()); //all, in EB order
        long total = transactions.stream().mapToLong(tx -> tx.length).sum();
        assertThat(peer.txsRequestBytes).hasSizeGreaterThan(1).allMatch(bytes -> bytes <= limit);
        assertThat(peer.txsRequestBytes.stream().mapToLong(Long::longValue).sum()).isEqualTo(total);
        assertThat(peer.txsRequestBytes.size()).isGreaterThanOrEqualTo((int) ((total + limit - 1) / limit));
        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void aRelayEnforcingTheLimitRefusesOneRequestForTheWholeEndorserBlock() {
        //the control for the batching test: the same relay refuses a request above its limit
        peer.ebTransactions = transactions;
        peer.txsRequestLimit = 20_000;

        assertThatThrownBy(() -> complete(announcement, deadline(5_000))).isInstanceOf(Exception.class);
        assertThat(peer.txsRequestBytes).hasSize(1).allMatch(bytes -> bytes > 20_000);
    }

    @Test
    void aStallInALaterBatchFailsAtTheStallLimit() throws Exception {
        peer.ebTransactions = transactions;
        peer.txsRequestsAnswered = 1; //the first batch is answered, the second never
        resolver.close();
        cache = new EbAnnouncementCache();
        resolver = new EndorserBlockResolver(() -> new PeerAddress("127.0.0.1", peer.port()), () -> FakeN2NPeer.MAGIC,
                cache, null, EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 1_000,
                20_000);

        long start = System.nanoTime();
        assertThatThrownBy(() -> complete(announcement, deadline(10_000)))
                .isInstanceOf(TimeoutException.class).hasMessageContaining("within 1000 ms");
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(millis).isBetween(1_000L, 3_500L); //the stall, not the 10 s deadline
        assertThat(peer.txsRequestBytes).hasSize(2); //no third request after the stalled one
    }

    @Test
    void aWrongTransactionInALaterBatchIsReportedByItsIndexInTheEndorserBlock() throws Exception {
        List<byte[]> served = new ArrayList<>(transactions);
        byte[] wrong = served.get(200).clone();
        wrong[wrong.length - 1] ^= 1;
        served.set(200, wrong);
        peer.ebTransactions = served;
        resolver.close();
        resolver = resolver(EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 20_000);

        assertThatThrownBy(() -> complete(announcement, deadline(10_000)))
                .hasMessageContaining("transaction 200 does not match");
    }

    @Test
    void batchesAreConsecutiveAndWithinTheLimit() {
        assertThat(EndorserBlockResolver.batches(List.of(), 500)).isEmpty();
        List<RawEbReferences.Entry> entries = sizes(300, 200, 500, 400, 100, 100);
        assertThat(EndorserBlockResolver.batches(entries, 500))
                .containsExactly(new int[]{0, 2}, new int[]{2, 3}, new int[]{3, 5}, new int[]{5, 6});
        assertThat(EndorserBlockResolver.batches(sizes(500), 500)).containsExactly(new int[]{0, 1}); //exactly the limit
        assertThat(EndorserBlockResolver.batches(sizes(100, 100), 500_000)).containsExactly(new int[]{0, 2});
        //an entry above the limit cannot be requested within it
        assertThatThrownBy(() -> EndorserBlockResolver.batches(sizes(100, 501), 500))
                .hasMessageContaining("transaction 1 declares 501 bytes");
    }

    @Test
    void theRequestCeilingIsTheProtocols() {
        //maxLeiosTxsRequestBytesSize = 500 * 1000 (ouroboros-consensus 840e789b, LeiosDemoOnlyTestFetch.hs)
        assertThat(EndorserBlockResolver.MAX_TXS_REQUEST_BYTES).isEqualTo(500_000);
    }

    @Test
    void anEntryAboveTheCeilingFailsTheAttemptBeforeAnyTransactionsRequest() throws Exception {
        byte[] references = references(entry(new byte[32], 600));
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(references)).serialize();
        resolver.close();
        resolver = resolver(EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 500);

        assertThatThrownBy(() -> complete(announce(references), deadline(5_000)))
                .hasMessageContaining("above the 500-byte request ceiling");
        assertThat(peer.received(19)).extracting(FakeN2NPeer.Received::tag).containsExactly(1); //the EB only
    }

    @Test
    void aRangeBitmapSpansWindows() {
        assertThat(EndorserBlockResolver.range(62, 66).getWindows())
                .containsExactly(java.util.Map.entry(0, 0b11L), java.util.Map.entry(1, 0b11L << 62));
        assertThat(EndorserBlockResolver.range(0, 236)).isEqualTo(
                com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap.firstN(236));
    }

    @Test
    void theSideConnectionFollowsTheMainConnectionsAddress() throws Exception {
        try (FakeN2NPeer other = new FakeN2NPeer()) {
            other.blockReply = peer.blockReply;
            other.txsReply = peer.txsReply;
            AtomicReference<PeerAddress> main = new AtomicReference<>(new PeerAddress("127.0.0.1", peer.port()));
            resolver.close();
            cache = new EbAnnouncementCache();
            resolver = new EndorserBlockResolver(main::get, () -> FakeN2NPeer.MAGIC, cache, null,
                    EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS,
                    EndorserBlockResolver.STALL_MILLIS, EndorserBlockResolver.MAX_TXS_REQUEST_BYTES);

            complete(announcement, deadline(5_000));
            EndorserBlockResolver.Side first = resolver.currentSide();
            main.set(new PeerAddress("127.0.0.1", other.port())); //the main connection reconnected elsewhere
            complete(announcement, deadline(5_000));

            assertThat(first.closed).isDone();
            assertThat(resolver.currentSide()).isNotSameAs(first);
            assertThat(peer.connections.get()).isEqualTo(1);
            assertThat(other.connections.get()).isEqualTo(1);
        }
    }

    @Test
    void theSideConnectionIsReused() throws Exception {
        complete(announcement, deadline(5_000));
        complete(announcement, deadline(5_000));

        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void anEndorserBlockOfTheWrongSizeOrHashIsRejected() {
        EbAnnouncement wrongSize = new EbAnnouncement(EB, announcement.getSize() + 1);
        assertThatThrownBy(() -> complete(wrongSize, deadline(5_000)))
                .hasMessageContaining("size");

        EbAnnouncement wrongHash = new EbAnnouncement("00".repeat(32), announcement.getSize());
        assertThatThrownBy(() -> complete(wrongHash, deadline(5_000)))
                .hasMessageContaining("hash");
    }

    @Test
    void anEmptyEndorserBlockCompletesTheBlockWithNoTransactions() throws Exception {
        byte[] empty = new byte[]{(byte) 0xa0};
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(empty)).serialize();

        Block complete = completeBlock(announce(empty), deadline(5_000));

        assertThat(complete.getTransactionBodies()).isEmpty();
        assertThat(complete.getLeiosEndorserBlock().getTxCount()).isZero();
        assertThat(peer.received(19)).extracting(FakeN2NPeer.Received::tag).containsExactly(1); //no tx request

        EbAnnouncement wrongHash = new EbAnnouncement("00".repeat(32), 1); //still checked
        assertThatThrownBy(() -> complete(wrongHash, deadline(5_000))).hasMessageContaining("hash");
    }

    @Test
    void aMappingFailureClosesTheSideConnection() throws Exception {
        //a transaction in the mempool form [body, witnesses, aux] that matches its entry: checked, then not mappable
        com.bloxbean.cardano.client.common.cbor.CborSpan tx = com.bloxbean.cardano.client.common.cbor.CborSpan.of(transactions.get(0));
        ByteArrayOutputStream three = new ByteArrayOutputStream();
        three.write(0x83);
        three.writeBytes(tx.get(0).bytes());
        three.writeBytes(tx.get(1).bytes());
        three.writeBytes(tx.get(2).bytes());
        byte[] mempoolForm = three.toByteArray();
        byte[] references = references(entry(Blake2bUtil.blake2bHash256(mempoolForm), mempoolForm.length));
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(references)).serialize();
        peer.txsReply = txsMessage(List.of(mempoolForm));
        AtomicReference<EndorserBlockResolver.Side> side = watchSide();

        assertThatThrownBy(() -> complete(announce(references), deadline(5_000))).isInstanceOf(RuntimeException.class);

        waitUntil(() -> side.get() != null, 1_000);
        assertThat(side.get().closed).isDone();
        assertThat(resolver.currentSide()).isNull();
        waitUntil(() -> peer.openConnections.get() == 0, 5_000);
    }

    @Test
    void aReplyThatDoesNotComeWithinTheCapFailsTheAttemptAndTheNextUsesAFreshConnection() throws Exception {
        resolver.close();
        resolver = new EndorserBlockResolver("127.0.0.1", peer.port(), () -> FakeN2NPeer.MAGIC, cache, null,
                EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 500);
        peer.silentLeiosFetchConnections = 1;

        long start = System.nanoTime();
        assertThatThrownBy(() -> complete(announcement, deadline(60_000)))
                .isInstanceOf(TimeoutException.class).hasMessageContaining("within 500 ms");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5_000);

        assertThat(complete(announcement, deadline(60_000))).hasSize(236);
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    @Test
    void aReplyThatKeepsArrivingMayTakeLongerThanTheStallLimit() throws Exception {
        resolver.close();
        resolver = new EndorserBlockResolver("127.0.0.1", peer.port(), () -> FakeN2NPeer.MAGIC, cache, null,
                EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 1_000);
        peer.leiosFetchSegmentBytes = 6_000; //the transactions reply: 10 segments, 200 ms apart
        peer.leiosFetchSegmentDelayMillis = 200;

        long start = System.nanoTime();
        assertThat(complete(announcement, deadline(30_000))).hasSize(236);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isGreaterThan(1_500); //> the limit
        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void aReplyThatStopsArrivingFailsAtTheStallLimit() throws Exception {
        resolver.close();
        resolver = new EndorserBlockResolver("127.0.0.1", peer.port(), () -> FakeN2NPeer.MAGIC, cache, null,
                EndorserBlockResolver.KEEP_ALIVE_MILLIS, EndorserBlockResolver.MAX_IDLE_MILLIS, 1_000);
        peer.leiosFetchSegmentBytes = 6_000;
        peer.leiosFetchSegmentDelayMillis = 100;
        peer.leiosFetchTxsSegmentsThenSilent = 3;

        long start = System.nanoTime();
        assertThatThrownBy(() -> complete(announcement, deadline(30_000)))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("nothing received for the endorser block transactions within 1000 ms");
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(took).isGreaterThanOrEqualTo(1_000).isLessThan(3_500); //~1.2 s: 200 ms of segments, then the limit
    }

    @Test
    void anEndorserBlockListingATransactionTwiceIsRejectedBeforeAnyTransactionIsRequested() {
        byte[] tx = transactions.get(0);
        byte[] references = references(entry(Blake2bUtil.blake2bHash256(tx), tx.length),
                entry(Blake2bUtil.blake2bHash256(tx), tx.length));
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(references)).serialize();

        assertThatThrownBy(() -> complete(announce(references), deadline(5_000)))
                .hasMessageContaining("twice");
        assertThat(peer.received(19)).extracting(FakeN2NPeer.Received::tag).doesNotContain(3);
    }

    @Test
    void anEntryHashThatIsNot32BytesIsRejected() {
        byte[] tx = transactions.get(0);
        byte[] references = references(entry(Arrays.copyOf(Blake2bUtil.blake2bHash256(tx), 31), tx.length));
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(references)).serialize();

        assertThatThrownBy(() -> complete(announce(references), deadline(5_000)))
                .hasMessageContaining("32 bytes");
        assertThat(peer.received(19)).extracting(FakeN2NPeer.Received::tag).doesNotContain(3);
    }

    @Test
    void aTransactionOfTheRightHashButAnotherSizeThanItsEntryIsRejected() {
        byte[] tx = transactions.get(0);
        byte[] references = references(entry(Blake2bUtil.blake2bHash256(tx), tx.length + 1));
        peer.blockReply = new MsgLeiosBlock(LeiosRawCbor.of(references)).serialize();
        peer.txsReply = txsMessage(List.of(tx));

        assertThatThrownBy(() -> complete(announce(references), deadline(5_000)))
                .hasMessageContaining("transaction 0 does not match");
    }

    @Test
    void aTransactionThatDoesNotMatchItsEntryIsRejected() throws Exception {
        List<byte[]> tampered = new ArrayList<>(transactions);
        byte[] last = tampered.get(235).clone();
        last[last.length - 2] ^= 1;
        tampered.set(235, last);
        peer.txsReply = txsMessage(tampered);

        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("transaction 235");

        peer.txsReply = txsMessage(transactions.subList(0, 235));
        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("Expected 236");
    }

    @Test
    void aRefusedHandshakeFailsTheAttemptAtOnce() {
        peer.handshake = FakeN2NPeer.Handshake.REFUSE;
        long start = System.nanoTime();

        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("refused");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(3_000);
    }

    @Test
    void aVersionThatWasNotOfferedOrBeforeV15OrAWrongMagicIsRejected() {
        peer.acceptVersion = 17;
        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("not offered");

        peer.acceptVersion = 100; //app-layer
        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("not offered");

        peer.acceptVersion = 14;
        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("before V15");

        peer.acceptVersion = 15;
        peer.acceptMagic = 2;
        assertThatThrownBy(() -> complete(announcement, deadline(5_000)))
                .hasMessageContaining("magic");
    }

    @Test
    void aPeerSilentBeforeTheHandshakeEndsAtTheDeadlineAndLeavesNothingRunning() throws Exception {
        peer.handshake = FakeN2NPeer.Handshake.SILENT;
        AtomicReference<EndorserBlockResolver.Side> side = watchSide();

        assertThatThrownBy(() -> complete(announcement, deadline(500)))
                .isInstanceOf(TimeoutException.class);

        waitUntil(() -> side.get() != null, 1_000);
        waitUntil(() -> threads("yaci-leios-eb-connect").isEmpty(), 10_000); //the start thread ended
        assertThat(side.get().client.isRunning()).isFalse();
        waitUntil(() -> peer.openConnections.get() == 0, 5_000);
    }

    @Test
    void aStuckHandshakeLeavesBudgetForAnotherAttempt() throws Exception {
        peer.handshake = FakeN2NPeer.Handshake.SILENT;
        long start = System.nanoTime();
        assertThatThrownBy(() -> complete(announcement, deadline(60_000)))
                .isInstanceOf(TimeoutException.class);
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(millis).isBetween(EndorserBlockResolver.HANDSHAKE_CAP_MILLIS - 500,
                EndorserBlockResolver.HANDSHAKE_CAP_MILLIS + 5_000);
    }

    @Test
    void aPeerClosingBetweenTheEndorserBlockAndTheTransactionsFailsTheAttemptAtOnce() throws Exception {
        peer.closeAfterBlockReply = true;
        long start = System.nanoTime();

        assertThatThrownBy(() -> complete(announcement, deadline(20_000)))
                .hasMessageContaining("closed");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5_000);
    }

    @Test
    void aSilentPeerFailsTheAttemptAndTheNextAttemptSendsItsRequestAgain() throws Exception {
        peer.fetch = FakeN2NPeer.Fetch.SILENT;
        assertThatThrownBy(() -> complete(announcement, deadline(500)))
                .isInstanceOf(TimeoutException.class);

        peer.fetch = FakeN2NPeer.Fetch.ANSWER;
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);

        List<FakeN2NPeer.Received> requests = peer.received(19).stream().filter(r -> r.tag() == 1).toList();
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).connection()).isNotEqualTo(requests.get(1).connection());
    }

    @Test
    void aPeerClosingWithoutAReplyFailsTheAttemptBeforeTheDeadline() throws Exception {
        peer.fetch = FakeN2NPeer.Fetch.CLOSE;
        long start = System.nanoTime();
        assertThatThrownBy(() -> complete(announcement, deadline(10_000)))
                .hasMessageContaining("closed");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5_000);

        peer.fetch = FakeN2NPeer.Fetch.ANSWER;
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);
    }

    @Test
    void lateCallbacksOfAClosedConnectionAreIgnored() throws Exception {
        peer.fetch = FakeN2NPeer.Fetch.SILENT;
        AtomicReference<EndorserBlockResolver.Side> first = watchSide();
        assertThatThrownBy(() -> complete(announcement, deadline(500)))
                .isInstanceOf(TimeoutException.class);
        waitUntil(() -> first.get() != null, 1_000);

        peer.fetch = FakeN2NPeer.Fetch.ANSWER;
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);
        EndorserBlockResolver.Side second = resolver.currentSide();
        assertThat(second).isNotSameAs(first.get());

        //the closed connection's agent reports a late reply and a disconnect: only its own attempt hears them
        first.get().fetchAgent.receiveResponse(LeiosFetchStateBase.deserialize(peer.blockReply));
        first.get().fetchAgent.disconnected();

        assertThat(resolver.currentSide()).isSameAs(second);
        assertThat(second.closed).isNotDone();
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    // ADR 0017 D2: the side connection is kept alive and reused for the whole start

    private long keepAlivesReceived() {
        return peer.received.stream().filter(m -> m.protocol() == 8 && m.tag() == 0).count();
    }

    @Test
    void aKeptAliveSideConnectionIsReusedPastTheOldAgeLimit() throws Exception {
        resolver.close();
        resolver = resolver(200, 600_000);
        complete(announcement, deadline(5_000));
        Thread.sleep(1_500); //ADR 0016 replaced a side connection this old (with its limits scaled down)
        complete(announcement, deadline(5_000));

        assertThat(peer.connections.get()).isEqualTo(1);
        assertThat(keepAlivesReceived()).isGreaterThanOrEqualTo(3); //each answered before the next (I2)
    }

    @Test
    void anUnansweredKeepAliveClosesTheSideConnectionAndTheNextFetchOpensANewOne() throws Exception {
        resolver.close();
        resolver = resolver(200, 600_000);
        peer.silentKeepAlive = true;
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side side = resolver.currentSide();

        waitUntil(() -> side.closed.isDone(), 5_000);
        assertThat(side.closed).isCompletedExceptionally();
        assertThat(keepAlivesReceived()).isEqualTo(1); //at most one in flight (I2)

        peer.silentKeepAlive = false;
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    @Test
    void aClosedSideConnectionSendsNoKeepAlive() throws Exception {
        resolver.close();
        resolver = resolver(200, 600_000);
        complete(announcement, deadline(5_000));
        resolver.close();
        long sent = keepAlivesReceived();

        Thread.sleep(1_000);

        assertThat(keepAlivesReceived()).isEqualTo(sent); //I3
    }

    @Test
    void retiringAnOldSideConnectionDoesNotDetachItsReplacement() throws Exception {
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side first = resolver.currentSide();
        resolver.close();
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side second = resolver.currentSide();

        resolver.retire(first, new IllegalStateException("a late close of the old connection")); //I4

        assertThat(resolver.currentSide()).isSameAs(second);
        assertThat(second.closed).isNotDone();
    }

    @Test
    void aKeepAliveTickHeldAcrossCloseAndReplacementSendsNothingAndLeavesTheReplacement() throws Exception {
        resolver.close();
        resolver = resolver(200, 600_000);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean();
        resolver.beforeKeepAliveTick = () -> {
            if (held.compareAndSet(false, true)) { //hold the first tick only: the old connection's
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side first = resolver.currentSide();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        long sentByFirst = keepAlivesReceivedOn(1);

        resolver.close(); //the held tick has passed no check yet
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side second = resolver.currentSide();
        release.countDown();
        Thread.sleep(600); //the held tick runs, then the replacement's ticks

        assertThat(first.closed).isDone();
        assertThat(keepAlivesReceivedOn(1)).isEqualTo(sentByFirst); //I3: the old connection wrote nothing more
        assertThat(resolver.currentSide()).isSameAs(second); //I4
        assertThat(second.closed).isNotDone();
    }

    @Test
    void aKeepAliveTickThatThrowsClosesTheSideConnection() throws Exception {
        resolver.close();
        resolver = resolver(200, 600_000);
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side side = resolver.currentSide();
        resolver.beforeKeepAliveTick = () -> {
            throw new IllegalStateException("a bug in the tick");
        };

        waitUntil(() -> side.closed.isDone(), 5_000);

        assertThat(side.closed).isCompletedExceptionally();
        assertThat(resolver.currentSide()).isNull();
    }

    private long keepAlivesReceivedOn(int connection) {
        return peer.received.stream()
                .filter(m -> m.connection() == connection && m.protocol() == 8 && m.tag() == 0).count();
    }

    @Test
    void anIdleSideConnectionClosesItself() throws Exception {
        resolver.close();
        resolver = resolver(200, 1_000);
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side side = resolver.currentSide();

        waitUntil(() -> side.closed.isDone(), 5_000);

        waitUntil(() -> peer.openConnections.get() == 0, 5_000);
        assertThat(complete(announcement, deadline(5_000))).hasSize(236);
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    @Test
    void theSideConnectionIsReplacedWhenIdle() throws Exception {
        resolver.close();
        resolver = resolver(600_000, 1_500);
        complete(announcement, deadline(5_000));
        complete(announcement, deadline(5_000)); //not idle yet: reused
        assertThat(peer.connections.get()).isEqualTo(1);
        Thread.sleep(2_000);
        complete(announcement, deadline(5_000));
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    @Test
    void closeEndsTheIdleSideConnectionAndItsEventLoop() throws Exception {
        complete(announcement, deadline(5_000));
        EndorserBlockResolver.Side side = resolver.currentSide();

        resolver.close();

        waitUntil(() -> peer.openConnections.get() == 0, 5_000);
        assertEventLoopTerminates(side.client);
    }

    static void assertEventLoopTerminates(NodeClient client) throws Exception {
        Field field = NodeClient.class.getDeclaredField("workerGroup");
        field.setAccessible(true);
        java.util.concurrent.ExecutorService group = (java.util.concurrent.ExecutorService) field.get(client);
        if (group != null)
            assertThat(group.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
    }

    private EndorserBlockResolver resolver(long keepAliveMillis, long maxIdleMillis) {
        return resolver(keepAliveMillis, maxIdleMillis, EndorserBlockResolver.MAX_TXS_REQUEST_BYTES);
    }

    private EndorserBlockResolver resolver(long keepAliveMillis, long maxIdleMillis, long maxTxsRequestBytes) {
        cache = new EbAnnouncementCache();
        return new EndorserBlockResolver(() -> new PeerAddress("127.0.0.1", peer.port()), () -> FakeN2NPeer.MAGIC,
                cache, new ParentBlockLookup("127.0.0.1", peer.port(),
                        com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant
                                .v4AndAbove(FakeN2NPeer.MAGIC)),
                keepAliveMillis, maxIdleMillis, EndorserBlockResolver.STALL_MILLIS, maxTxsRequestBytes);
    }

    private static List<RawEbReferences.Entry> sizes(long... sizes) {
        List<RawEbReferences.Entry> entries = new ArrayList<>();
        for (long size : sizes)
            entries.add(new RawEbReferences.Entry(new byte[32], size));
        return entries;
    }

    /** Completes block 31396, whose parent announced {@code announced} at the parent's slot: the tx ids. */
    private List<String> complete(EbAnnouncement announced, AttemptDeadline deadline) throws Exception {
        return completeBlock(announced, deadline).getTransactionBodies().stream()
                .map(com.bloxbean.cardano.yaci.core.model.TransactionBody::getTxHash).toList();
    }

    private Block completeBlock(EbAnnouncement announced, AttemptDeadline deadline) throws Exception {
        cache.put(certifying.getHeader().getHeaderBody().getPrevHash(), point.getSlot(), announced);
        return resolver.complete(certifying, null, deadline);
    }

    private AtomicReference<EndorserBlockResolver.Side> watchSide() {
        AtomicReference<EndorserBlockResolver.Side> side = new AtomicReference<>();
        Thread watcher = new Thread(() -> {
            long end = System.currentTimeMillis() + 5_000;
            while (side.get() == null && System.currentTimeMillis() < end) {
                side.set(resolver.currentSide());
                Thread.onSpinWait();
            }
        });
        watcher.setDaemon(true);
        watcher.start();
        return side;
    }

    static List<Thread> threads(String name) {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals(name) && t.isAlive())
                .toList();
    }

    /** An EB's references: a map of tx hash to size, with the sizes as 2-byte uints. */
    private static byte[] references(byte[]... entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xa0 + entries.length);
        for (byte[] entry : entries)
            out.writeBytes(entry);
        return out.toByteArray();
    }

    private static byte[] entry(byte[] hash, int size) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x58);
        out.write(hash.length);
        out.writeBytes(hash);
        out.write(0x19);
        out.write((size >> 8) & 0xff);
        out.write(size & 0xff);
        return out.toByteArray();
    }

    private static EbAnnouncement announce(byte[] references) {
        return new EbAnnouncement(HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(references)), references.length);
    }

    static byte[] txsMessage(List<byte[]> transactions) {
        Array list = new Array();
        for (byte[] tx : transactions) {
            ByteString item = new ByteString(tx);
            item.setTag(new Tag(24));
            list.add(item);
        }
        return CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(4)).add(list));
    }

    static AttemptDeadline deadline(long millis) {
        return new AttemptDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis), new CompletableFuture<>());
    }

    static void waitUntil(java.util.function.BooleanSupplier condition, long millis) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end)
            Thread.sleep(20);
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
