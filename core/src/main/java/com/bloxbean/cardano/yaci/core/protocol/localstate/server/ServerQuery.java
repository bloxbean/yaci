package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

/** A local state query as the server decoded it ({@link ServerQueryDecoder}); one record per query served. */
public sealed interface ServerQuery permits ServerQuery.SystemStart, ServerQuery.ChainBlockNo, ServerQuery.ChainPoint,
        ServerQuery.CurrentEra, ServerQuery.Interpreter, ServerQuery.EraScoped {

    /** cardano-node's order of transaction inputs (Haskell's derived Ord on TxIn): tx hash bytes, then index. */
    Comparator<TransactionInput> TX_IN_ORDER = Comparator
            .<TransactionInput, byte[]>comparing(i -> HexUtil.decodeHexString(i.getTransactionId()),
                    Arrays::compareUnsigned)
            .thenComparingInt(TransactionInput::getIndex);

    /** Raw address bytes, unsigned lexicographic. */
    Comparator<byte[]> BYTES_ORDER = Arrays::compareUnsigned;

    /** {@code [1]} */
    record SystemStart() implements ServerQuery {
    }

    /** {@code [2]} */
    record ChainBlockNo() implements ServerQuery {
    }

    /** {@code [3]} */
    record ChainPoint() implements ServerQuery {
    }

    /** QueryHardFork GetCurrentEra {@code [0, [2, [1]]]} */
    record CurrentEra() implements ServerQuery {
    }

    /** QueryHardFork GetInterpreter {@code [0, [2, [0]]]} */
    record Interpreter() implements ServerQuery {
    }

    /** A query wrapped in QueryIfCurrent {@code [0, [0, [era, query]]]}: answered only when the ledger is in {@link #era()}. */
    sealed interface EraScoped extends ServerQuery permits LedgerTip, CurrentPParams, GenesisConfig, UtxoByTxIn, UtxoByAddress {
        Era era();
    }

    /** GetLedgerTip {@code [0]} */
    record LedgerTip(Era era) implements EraScoped {
        public LedgerTip {
            Objects.requireNonNull(era, "era");
        }
    }

    /** GetCurrentPParams {@code [3]} */
    record CurrentPParams(Era era) implements EraScoped {
        public CurrentPParams {
            Objects.requireNonNull(era, "era");
        }
    }

    /** GetGenesisConfig {@code [11]} */
    record GenesisConfig(Era era) implements EraScoped {
        public GenesisConfig {
            Objects.requireNonNull(era, "era");
        }
    }

    /** GetUTxOByTxIn {@code [15, set]}; {@code inputs} sorted in {@link #TX_IN_ORDER}, each once. */
    record UtxoByTxIn(Era era, SortedSet<TransactionInput> inputs) implements EraScoped {
        public UtxoByTxIn {
            Objects.requireNonNull(era, "era");
            inputs = sorted(inputs, TX_IN_ORDER);
        }

        public UtxoByTxIn(Era era, Collection<TransactionInput> inputs) {
            this(era, sorted(inputs, TX_IN_ORDER));
        }
    }

    /** GetUTxOByAddress {@code [6, set]}; {@code addresses} sorted in {@link #BYTES_ORDER}, each once. */
    record UtxoByAddress(Era era, SortedSet<byte[]> addresses) implements EraScoped {
        public UtxoByAddress {
            Objects.requireNonNull(era, "era");
            addresses = sorted(addresses, BYTES_ORDER);
        }

        public UtxoByAddress(Era era, Collection<byte[]> addresses) {
            this(era, sorted(addresses, BYTES_ORDER));
        }
    }

    private static <T> SortedSet<T> sorted(Collection<T> items, Comparator<T> order) {
        TreeSet<T> set = new TreeSet<>(order);
        set.addAll(Objects.requireNonNull(items, "items"));
        return Collections.unmodifiableSortedSet(set);
    }
}
