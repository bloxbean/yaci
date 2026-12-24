package com.bloxbean.cardano.yaci.core.protocol.localtx.server;

import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider.SubmitResult.Rejected;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SubmitResultRejectedTest {

    @Test
    void rejectionsWithEqualEraAndErrorBytesAreEqualAndHashAlike() {
        Rejected a = new Rejected(6, new byte[]{(byte) 0x81, 0x00});
        Rejected b = new Rejected(6, new byte[]{(byte) 0x81, 0x00});

        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void rejectionsDifferByEraOrErrorBytes() {
        Rejected a = new Rejected(6, new byte[]{(byte) 0x81, 0x00});
        assertThat(a).isNotEqualTo(new Rejected(5, new byte[]{(byte) 0x81, 0x00}));
        assertThat(a).isNotEqualTo(new Rejected(6, new byte[]{(byte) 0x81, 0x01}));
    }

    @Test
    void toStringShowsTheErrorBytesAsHex() {
        assertThat(new Rejected(6, new byte[]{(byte) 0x81, 0x00}).toString())
                .contains("eraIndex=6")
                .contains("8100")
                .doesNotContain("[B@");
    }
}
