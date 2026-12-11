package com.bloxbean.cardano.yaci.core.protocol.handshake.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import lombok.*;

import java.util.HashMap;
import java.util.Map;

@Getter
@AllArgsConstructor
@EqualsAndHashCode
@ToString
@Builder(toBuilder = true)
public class VersionTable implements Message {
    private volatile Map<Long, VersionData> versionDataMap = new HashMap<>();

    public void add(long protocol, VersionData versionData) {
        versionDataMap.put(protocol, versionData);
    }

    /**
     * Removes {@code protocol} from this table. The map is replaced, not changed, so a proposal being built from the
     * table on another thread sees the table before or after the removal.
     *
     * @return whether the table had it
     */
    public synchronized boolean remove(long protocol) {
        if (!versionDataMap.containsKey(protocol))
            return false;
        Map<Long, VersionData> without = new HashMap<>(versionDataMap);
        without.remove(protocol);
        versionDataMap = without;
        return true;
    }
}
