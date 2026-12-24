package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server;

import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot.MempoolTx;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MempoolTxTest {

    private static byte[] id(int fill) {
        byte[] id = new byte[32];
        Arrays.fill(id, (byte) fill);
        return id;
    }

    @Test
    void txsWithEqualContentAreEqualAndHashAlike() {
        MempoolTx a = new MempoolTx(6, id(0xab), new byte[]{(byte) 0x84, 0x01});
        MempoolTx b = new MempoolTx(6, id(0xab), new byte[]{(byte) 0x84, 0x01});

        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void txsDifferByEraIdOrCbor() {
        MempoolTx a = new MempoolTx(6, id(0xab), new byte[]{(byte) 0x84, 0x01});
        assertThat(a).isNotEqualTo(new MempoolTx(5, id(0xab), new byte[]{(byte) 0x84, 0x01}));
        assertThat(a).isNotEqualTo(new MempoolTx(6, id(0xac), new byte[]{(byte) 0x84, 0x01}));
        assertThat(a).isNotEqualTo(new MempoolTx(6, id(0xab), new byte[]{(byte) 0x84, 0x02}));
    }

    @Test
    void snapshotsWithEqualTxContentAreEqual() {
        MempoolSnapshot a = new MempoolSnapshot(10, 1, List.of(new MempoolTx(6, id(1), new byte[]{1})), 100, 1);
        MempoolSnapshot b = new MempoolSnapshot(10, 1, List.of(new MempoolTx(6, id(1), new byte[]{1})), 100, 1);
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void toStringShowsTheIdAndCborAsHex() {
        String text = new MempoolTx(6, id(0xab), new byte[]{(byte) 0x84, 0x01}).toString();
        assertThat(text)
                .contains("ab".repeat(32))
                .contains("8401")
                .doesNotContain("[B@");
    }
}
