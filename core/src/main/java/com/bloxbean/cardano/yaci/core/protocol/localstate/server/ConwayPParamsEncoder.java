package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.math.BigInteger;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Encodes Conway protocol parameters as GetCurrentPParams answers them: the ledger's {@code ConwayPParams}, a
 * 31-element list in the order {@code CurrentProtocolParamsQuery} reads it back. Every field is required.
 * <pre>
 *  0 minFeeA            1 minFeeB              2 maxBlockBodySize     3 maxTxSize           4 maxBlockHeaderSize
 *  5 keyDeposit         6 poolDeposit          7 eMax                 8 nOpt                9 a0 (rational)
 * 10 rho (rational)    11 tau (rational)      12 [major, minor]      13 minPoolCost        14 coinsPerUTxOByte
 * 15 costModels        16 [priceMem, priceSteps]                     17 maxTxExUnits [mem, steps]
 * 18 maxBlockExUnits   19 maxValSize          20 collateralPercent   21 maxCollateralInputs
 * 22 pool voting thresholds (5)               23 DRep voting thresholds (10)
 * 24 committeeMinSize  25 committeeMaxTermLength                     26 govActionLifetime
 * 27 govActionDeposit  28 drepDeposit         29 drepActivity        30 minFeeRefScriptCostPerByte (rational)
 * </pre>
 * Rationals are tag 30 {@code [numerator, denominator]}, as stored (not reduced).
 */
// Byte-exact with cardano-node 11.0.1 (ServerQueryCodecGoldenTest, preview conn 7): a 31-element definite list, cost
// models as above, rationals as tag 30 [n, d] as stored, integers in their shortest form.
public final class ConwayPParamsEncoder {
    private static final int CONWAY_PPARAMS_SIZE = 31;

    private ConwayPParamsEncoder() {
    }

    public static byte[] encode(ProtocolParamUpdate p) {
        return CborSerializationUtil.serialize(fields(p), false);
    }

    static Array fields(ProtocolParamUpdate p) {
        Objects.requireNonNull(p, "protocol parameters");
        Array a = new Array();
        a.add(uint(p.getMinFeeA(), "minFeeA"));
        a.add(uint(p.getMinFeeB(), "minFeeB"));
        a.add(uint(p.getMaxBlockSize(), "maxBlockSize"));
        a.add(uint(p.getMaxTxSize(), "maxTxSize"));
        a.add(uint(p.getMaxBlockHeaderSize(), "maxBlockHeaderSize"));
        a.add(uint(p.getKeyDeposit(), "keyDeposit"));
        a.add(uint(p.getPoolDeposit(), "poolDeposit"));
        a.add(uint(p.getMaxEpoch(), "maxEpoch"));
        a.add(uint(p.getNOpt(), "nOpt"));
        a.add(rational(p.getPoolPledgeInfluence(), "poolPledgeInfluence"));
        a.add(rational(p.getExpansionRate(), "expansionRate"));
        a.add(rational(p.getTreasuryGrowthRate(), "treasuryGrowthRate"));
        a.add(pair(uint(p.getProtocolMajorVer(), "protocolMajorVer"), uint(p.getProtocolMinorVer(), "protocolMinorVer")));
        a.add(uint(p.getMinPoolCost(), "minPoolCost"));
        a.add(uint(p.getAdaPerUtxoByte(), "adaPerUtxoByte"));
        a.add(costModels(p.getCostModels()));
        a.add(pair(rational(p.getPriceMem(), "priceMem"), rational(p.getPriceStep(), "priceStep")));
        a.add(pair(uint(p.getMaxTxExMem(), "maxTxExMem"), uint(p.getMaxTxExSteps(), "maxTxExSteps")));
        a.add(pair(uint(p.getMaxBlockExMem(), "maxBlockExMem"), uint(p.getMaxBlockExSteps(), "maxBlockExSteps")));
        a.add(uint(p.getMaxValSize(), "maxValSize"));
        a.add(uint(p.getCollateralPercent(), "collateralPercent"));
        a.add(uint(p.getMaxCollateralInputs(), "maxCollateralInputs"));
        a.add(poolVotingThresholds(p.getPoolVotingThresholds()));
        a.add(drepVotingThresholds(p.getDrepVotingThresholds()));
        a.add(uint(p.getCommitteeMinSize(), "committeeMinSize"));
        a.add(uint(p.getCommitteeMaxTermLength(), "committeeMaxTermLength"));
        a.add(uint(p.getGovActionLifetime(), "govActionLifetime"));
        a.add(uint(p.getGovActionDeposit(), "govActionDeposit"));
        a.add(uint(p.getDrepDeposit(), "drepDeposit"));
        a.add(uint(p.getDrepActivity(), "drepActivity"));
        a.add(rational(p.getMinFeeRefScriptCostPerByte(), "minFeeRefScriptCostPerByte"));
        if (a.getDataItems().size() != CONWAY_PPARAMS_SIZE) {
            throw new IllegalStateException("Conway parameters are " + CONWAY_PPARAMS_SIZE + " fields");
        }
        return a;
    }

    /**
     * {@code {language: [cost, ...]}}: a definite map, languages ascending, each model an indefinite list of its costs,
     * as cardano-node 11.0.1 sends them whatever form the stored model's CBOR has.
     */
    private static Map costModels(java.util.Map<Integer, String> costModels) {
        Objects.requireNonNull(costModels, "costModels");
        Map map = new Map();
        new TreeMap<>(costModels).forEach((language, hex) -> {
            Array stored = (Array) CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(hex));
            Array costs = new Array();
            costs.setChunked(true);
            for (DataItem cost : stored.getDataItems()) {
                if (!Special.BREAK.equals(cost)) costs.add(cost);
            }
            costs.add(Special.BREAK);
            map.put(new UnsignedInteger(language), costs);
        });
        return map;
    }

    private static Array poolVotingThresholds(PoolVotingThresholds t) {
        Objects.requireNonNull(t, "poolVotingThresholds");
        Array a = new Array();
        a.add(rational(t.getPvtMotionNoConfidence(), "pvtMotionNoConfidence"));
        a.add(rational(t.getPvtCommitteeNormal(), "pvtCommitteeNormal"));
        a.add(rational(t.getPvtCommitteeNoConfidence(), "pvtCommitteeNoConfidence"));
        a.add(rational(t.getPvtHardForkInitiation(), "pvtHardForkInitiation"));
        a.add(rational(t.getPvtPPSecurityGroup(), "pvtPPSecurityGroup"));
        return a;
    }

    private static Array drepVotingThresholds(DrepVoteThresholds t) {
        Objects.requireNonNull(t, "drepVotingThresholds");
        Array a = new Array();
        a.add(rational(t.getDvtMotionNoConfidence(), "dvtMotionNoConfidence"));
        a.add(rational(t.getDvtCommitteeNormal(), "dvtCommitteeNormal"));
        a.add(rational(t.getDvtCommitteeNoConfidence(), "dvtCommitteeNoConfidence"));
        a.add(rational(t.getDvtUpdateToConstitution(), "dvtUpdateToConstitution"));
        a.add(rational(t.getDvtHardForkInitiation(), "dvtHardForkInitiation"));
        a.add(rational(t.getDvtPPNetworkGroup(), "dvtPPNetworkGroup"));
        a.add(rational(t.getDvtPPEconomicGroup(), "dvtPPEconomicGroup"));
        a.add(rational(t.getDvtPPTechnicalGroup(), "dvtPPTechnicalGroup"));
        a.add(rational(t.getDvtPPGovGroup(), "dvtPPGovGroup"));
        a.add(rational(t.getDvtTreasuryWithdrawal(), "dvtTreasuryWithdrawal"));
        return a;
    }

    private static Array pair(DataItem first, DataItem second) {
        Array a = new Array();
        a.add(first);
        a.add(second);
        return a;
    }

    private static DataItem rational(UnitInterval value, String field) {
        return CborSerializationUtil.serializeRational(Objects.requireNonNull(value, field));
    }

    private static UnsignedInteger uint(Number value, String field) {
        Objects.requireNonNull(value, field);
        return value instanceof BigInteger big ? new UnsignedInteger(big) : new UnsignedInteger(value.longValue());
    }
}
