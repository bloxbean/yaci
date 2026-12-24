package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The ledger state at one acquired point; every query of an acquired session is answered from it. Methods are called
 * off the event loop and may block.
 */
public interface LedgerSnapshot extends AutoCloseable {

    /** The acquired point; {@link Point#ORIGIN} at origin. Answers GetChainPoint and GetLedgerTip. */
    Point point();

    /** The block number at {@link #point()}; empty at origin. Answers GetChainBlockNo. */
    OptionalLong blockNo();

    /** The chain's system start. Answers GetSystemStart. */
    SystemStartResult systemStart();

    /** The era of the ledger at {@link #point()}. Answers GetCurrentEra; era queries for another era get a mismatch. */
    Era currentEra();

    /**
     * The hard-fork interpreter, one summary per era from Byron; the last is open (end null). Answers GetInterpreter.
     * {@link EraSummary.Bound#time()} is in picoseconds since the system start, as cardano-node sends it (preview's
     * Conway start is 55814400 s, sent as 55814400000000000000); slot lengths are in milliseconds.
     */
    List<EraSummary> interpreter();

    /**
     * The network's Shelley genesis CBOR for GetGenesisConfig, without MsgResult or QueryIfCurrent.
     * The provider can cache it per negotiated wire version (V23 has 15 fields, V24 has 16).
     * Return null if unavailable. The CLI requests it before querying protocol parameters.
     */
    default byte[] genesisConfig(long n2cVersion) {
        return null;
    }

    /** The protocol parameters in force. Answers GetCurrentPParams. */
    ProtocolParamUpdate currentPParams();

    /**
     * The unspent outputs among {@code in}; inputs that are spent or unknown are left out.
     *
     * @return each found input with its output's CBOR exactly as stored on chain (it is served as is)
     */
    Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in);

    /**
     * The unspent outputs at any of {@code addrs} (raw address bytes).
     * <p>
     * {@code addrs} is a {@link java.util.SortedSet} ordered by {@link ServerQuery#BYTES_ORDER}, so membership is by
     * the bytes' content: {@code contains} and the like work on a copy of an address. Do not copy it into a
     * {@code HashSet}, whose {@code byte[]} members compare by identity and would match nothing.
     *
     * @return each output's input with the output's CBOR exactly as stored on chain
     */
    Map<TransactionInput, byte[]> utxoByAddress(Set<byte[]> addrs);

    /** Releases the snapshot. Called once. */
    @Override
    void close();
}
