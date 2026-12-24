package com.bloxbean.cardano.yaci.core.n2c;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How {@link OgmiosOnLocalNodeServerTest} picks its Ogmios; runs on every OS, unlike the e2e test itself. */
class OgmiosE2eModeTest {

    @Test
    void bothSetMeansExternal() {
        assertThat(OgmiosOnLocalNodeServerTest.externalOgmios("ws://localhost:1337", "/tmp/node.socket")).isTrue();
    }

    @Test
    void neitherSetMeansContainer() {
        assertThat(OgmiosOnLocalNodeServerTest.externalOgmios(null, null)).isFalse();
        assertThat(OgmiosOnLocalNodeServerTest.externalOgmios(" ", "")).isFalse();
    }

    @Test
    void onlyOneSetFailsFast() {
        assertThatThrownBy(() -> OgmiosOnLocalNodeServerTest.externalOgmios("ws://localhost:1337", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("n2c.ogmios.socket");
        assertThatThrownBy(() -> OgmiosOnLocalNodeServerTest.externalOgmios(null, "/tmp/node.socket"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("n2c.ogmios.url");
    }

    @Test
    void trailingSlashesAreStrippedFromTheExternalUrl() {
        assertThat(OgmiosOnLocalNodeServerTest.stripTrailingSlashes("ws://localhost:1337///")).isEqualTo("ws://localhost:1337");
        assertThat(OgmiosOnLocalNodeServerTest.stripTrailingSlashes("ws://localhost:1337")).isEqualTo("ws://localhost:1337");
        assertThat(OgmiosOnLocalNodeServerTest.stripTrailingSlashes("ws://host/a/b/")).isEqualTo("ws://host/a/b");
        assertThat(OgmiosOnLocalNodeServerTest.stripTrailingSlashes("///")).isEmpty();
    }

    @Test
    void reconnectPatternMatchesALostConnectionLine() {
        assertThat(OgmiosOnLocalNodeServerTest.RECONNECT.matcher(
                "{\"severity\":\"Warning\",\"message\":{\"tag\":\"HealthFailedToConnect\",\"retryingIn\":5}}").find())
                .isTrue();
        assertThat(OgmiosOnLocalNodeServerTest.RECONNECT.matcher(
                "{\"health\":{\"connectionStatus\" : \"disconnected\"}}").find()).isTrue();
    }

    @Test
    void reconnectPatternIgnoresAConnectedLine() {
        assertThat(OgmiosOnLocalNodeServerTest.RECONNECT.matcher(
                "{\"health\":{\"connectionStatus\":\"connected\",\"currentEra\":\"conway\"}}").find()).isFalse();
    }
}
