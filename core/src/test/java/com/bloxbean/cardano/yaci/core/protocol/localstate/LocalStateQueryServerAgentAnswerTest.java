package com.bloxbean.cardano.yaci.core.protocol.localstate;

import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryServerAgent.Answer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.UnknownQueryException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LocalStateQueryServerAgentAnswerTest {

    @Test
    void answersWithEqualResultBytesAreEqualAndHashAlike() {
        Answer a = new Answer(new byte[]{(byte) 0x82, 0x01, 0x02}, null);
        Answer b = new Answer(new byte[]{(byte) 0x82, 0x01, 0x02}, null);

        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void answersWithDifferentResultBytesDiffer() {
        assertThat(new Answer(new byte[]{1}, null)).isNotEqualTo(new Answer(new byte[]{2}, null));
    }

    @Test
    void anUnknownAnswerEqualsOnlyTheSameException() {
        UnknownQueryException unknown = new UnknownQueryException("unknown", "8100");
        assertThat(new Answer(null, unknown)).isEqualTo(new Answer(null, unknown));
        assertThat(new Answer(null, unknown)).isNotEqualTo(new Answer(null, new UnknownQueryException("unknown", "8100")));
    }

    @Test
    void toStringShowsTheResultBytesAsHex() {
        assertThat(new Answer(new byte[]{(byte) 0x82, 0x01, 0x02}, null).toString())
                .contains("820102")
                .doesNotContain("[B@");
        assertThat(new Answer(null, null).toString()).contains("result=null");
    }
}
