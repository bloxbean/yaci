package com.bloxbean.cardano.yaci.core.protocol.handshake.util;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.OldN2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;

import java.util.HashMap;
import java.util.Map;

public class N2CVersionTableConstant {
    public final static long PROTOCOL_V1 = 1;
    public final static long PROTOCOL_V2 = 32770;
    public final static long PROTOCOL_V3 = 32771;
    public final static long PROTOCOL_V4 = 32772;
    public final static long PROTOCOL_V5 = 32773;
    public final static long PROTOCOL_V6 = 32774;
    public final static long PROTOCOL_V7 = 32775;
    public final static long PROTOCOL_V8 = 32776;
    public final static long PROTOCOL_V9 = 32777;
    public final static long PROTOCOL_V10 = 32778;
    public final static long PROTOCOL_V11 = 32779;
    public final static long PROTOCOL_V12 = 32780;
    public final static long PROTOCOL_V13 = 32781;
    public final static long PROTOCOL_V14 = 32782;
    public final static long PROTOCOL_V15 = 32783;
    public final static long PROTOCOL_V16 = 32784;
    public final static long PROTOCOL_V17 = 32785;
    public final static long PROTOCOL_V18 = 32786;
    public final static long PROTOCOL_V19 = 32787;
    public final static long PROTOCOL_V20 = 32788;
    public final static long PROTOCOL_V21 = 32789;
    public final static long PROTOCOL_V22 = 32790;
    public final static long PROTOCOL_V23 = 32791;
    public final static long PROTOCOL_V24 = 32792;

    public static VersionTable v1AndAbove(long networkMagic) {
        OldN2CVersionData oldVersionData = new OldN2CVersionData(networkMagic);
        N2CVersionData versionData = new N2CVersionData(networkMagic, false);

        Map<Long, VersionData> versionTableMap = new HashMap<>();
        versionTableMap.put(PROTOCOL_V1, oldVersionData);
        versionTableMap.put(PROTOCOL_V2, oldVersionData);
        versionTableMap.put(PROTOCOL_V3, oldVersionData);
        versionTableMap.put(PROTOCOL_V4, oldVersionData);
        versionTableMap.put(PROTOCOL_V5, oldVersionData);
        versionTableMap.put(PROTOCOL_V6, oldVersionData);
        versionTableMap.put(PROTOCOL_V7, oldVersionData);
        versionTableMap.put(PROTOCOL_V8, oldVersionData);
        versionTableMap.put(PROTOCOL_V9, oldVersionData);
        versionTableMap.put(PROTOCOL_V10, oldVersionData);
        versionTableMap.put(PROTOCOL_V11, oldVersionData);
        versionTableMap.put(PROTOCOL_V12, oldVersionData);
        versionTableMap.put(PROTOCOL_V13, oldVersionData);
        versionTableMap.put(PROTOCOL_V14, oldVersionData);
        versionTableMap.put(PROTOCOL_V15, versionData);
        versionTableMap.put(PROTOCOL_V16, versionData);
        versionTableMap.put(PROTOCOL_V17, versionData);
        versionTableMap.put(PROTOCOL_V18, versionData);
        versionTableMap.put(PROTOCOL_V19, versionData);
        versionTableMap.put(PROTOCOL_V20, versionData);
        versionTableMap.put(PROTOCOL_V21, versionData);
        versionTableMap.put(PROTOCOL_V22, versionData);
        versionTableMap.put(PROTOCOL_V23, versionData);
        versionTableMap.put(PROTOCOL_V24, versionData);

        return new VersionTable(versionTableMap);
    }

    /**
     * Version table for latest N2C protocol versions (V15 and above with query support)
     */
    public static VersionTable v15AndAbove(long networkMagic, boolean query) {
        N2CVersionData versionData = new N2CVersionData(networkMagic, query);

        Map<Long, VersionData> versionTableMap = new HashMap<>();
        versionTableMap.put(PROTOCOL_V15, versionData);
        versionTableMap.put(PROTOCOL_V16, versionData);
        versionTableMap.put(PROTOCOL_V17, versionData);
        versionTableMap.put(PROTOCOL_V18, versionData);
        versionTableMap.put(PROTOCOL_V19, versionData);
        versionTableMap.put(PROTOCOL_V20, versionData);
        versionTableMap.put(PROTOCOL_V21, versionData);
        versionTableMap.put(PROTOCOL_V22, versionData);
        versionTableMap.put(PROTOCOL_V23, versionData);
        versionTableMap.put(PROTOCOL_V24, versionData);

        return new VersionTable(versionTableMap);
    }

    /**
     * Version table for N2C V17 to V23 (what a current Ogmios proposes), all with {@code query=false}.
     */
    public static VersionTable v17ToV23(long networkMagic) {
        return serverVersions(networkMagic, PROTOCOL_V23);
    }

    /** Includes both versions offered by cardano-node 11.3.0 and retains older Ogmios clients. */
    public static VersionTable v17ToV24(long networkMagic) {
        return serverVersions(networkMagic, PROTOCOL_V24);
    }

    private static VersionTable serverVersions(long networkMagic, long latest) {
        Map<Long, VersionData> versionTableMap = new HashMap<>();
        for (long version = PROTOCOL_V17; version <= latest; version++) {
            versionTableMap.put(version, new N2CVersionData(networkMagic, false));
        }
        return new VersionTable(versionTableMap);
    }
}
