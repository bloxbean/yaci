package com.bloxbean.cardano.yaci.core.n2c;

import com.bloxbean.cardano.yaci.core.util.Waits;
import com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A real Ogmios v7.0.0 on a {@link LocalNodeServer} serving the golden transcript's values ({@link GoldenProviders}):
 * every JSON-RPC call the capture driver made (except evaluateTransaction, see {@link OgmiosDriverPlan#NOT_REPLAYED})
 * must get the same JSON Ogmios gave when it ran on cardano-node 11.0.1, and Ogmios must stay connected throughout.
 * <p>
 * Linux only: a Unix socket cannot cross Docker Desktop's VM on macOS. Opt in with {@code -Dn2c.ogmios.e2e=true}.
 * Two modes:
 * <ul>
 *   <li>Testcontainers (default): runs {@code cardanosolutions/ogmios:v7.0.0} with the socket's directory bind-mounted
 *   and a minimal preview node config from test resources ({@code /n2c/ogmios-preview-config}: Ogmios v7 reads only
 *   {@code ByronGenesisFile} and {@code ShelleyGenesisFile} from it, then {@code protocolConsts.k} from the Byron
 *   genesis and {@code networkMagic} and {@code systemStart} from the Shelley genesis).</li>
 *   <li>External: with {@code -Dn2c.ogmios.url=ws://host:port} and {@code -Dn2c.ogmios.socket=<path>} no container is
 *   started; the server binds the socket Ogmios was started with and the test talks to that Ogmios. Setting only
 *   one of the two fails the test at once. Optional
 *   {@code -Dn2c.ogmios.log=<file>} is Ogmios's log, for the no-reconnect check.</li>
 * </ul>
 */
@EnabledOnOs(OS.LINUX)
@EnabledIfSystemProperty(named = "n2c.ogmios.e2e", matches = "true")
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class OgmiosOnLocalNodeServerTest {
    /** The image and digest the golden transcript was captured with (README next to it). */
    static final String OGMIOS_IMAGE =
            "cardanosolutions/ogmios:v7.0.0@sha256:8892ef5f77b94f1c95427cf9f2b40e6235a32b27a8b1e378db02289f3991617f";
    private static final int OGMIOS_PORT = 1337;
    private static final String CONFIG_RESOURCE_DIR = "/n2c/ogmios-preview-config/";
    private static final List<String> CONFIG_FILES = List.of("config.json", "byron-genesis.json", "shelley-genesis.json");
    /**
     * Ogmios log lines that mean its node connection failed or was dropped: its health client logs
     * HealthFailedToConnect before each retry and HealthShutdown when it dies; a lost connection also resets the
     * reported status to disconnected.
     */
    static final Pattern RECONNECT = Pattern.compile(
            "HealthFailedToConnect|HealthShutdown|\"connectionStatus\"\\s*:\\s*\"disconnected\"");
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpClient http = HttpClient.newHttpClient();
    private LocalNodeServer server;
    private GenericContainer<?> ogmios;

    @AfterEach
    void cleanUp() {
        if (ogmios != null) ogmios.stop();
        if (server != null) server.shutdown();
        executor.shutdownNow();
    }

    /**
     * Whether to use an Ogmios that is already running: both {@code n2c.ogmios.url} and {@code n2c.ogmios.socket} are
     * set. Only one of them set is a mistake, reported at once rather than quietly running a container instead.
     */
    static boolean externalOgmios(String url, String socket) {
        if (notBlank(url) != notBlank(socket)) {
            throw new IllegalArgumentException("An external Ogmios needs both -Dn2c.ogmios.url and -Dn2c.ogmios.socket; "
                    + "only " + (notBlank(url) ? "n2c.ogmios.url" : "n2c.ogmios.socket") + " is set. Set "
                    + (notBlank(url) ? "n2c.ogmios.socket" : "n2c.ogmios.url")
                    + " too, or neither to run Ogmios in a container.");
        }
        return notBlank(url);
    }

    @Test
    void ogmiosAnswersAsOnCardanoNode() throws Exception {
        GoldenProviders golden = GoldenProviders.create();
        String externalUrl = System.getProperty("n2c.ogmios.url");
        String externalSocket = System.getProperty("n2c.ogmios.socket");
        boolean external = externalOgmios(externalUrl, externalSocket);

        String httpBase;
        String wsBase;
        Supplier<String> logs;
        if (external) {
            server = startServer(Path.of(externalSocket), golden);
            wsBase = stripTrailingSlashes(externalUrl);
            httpBase = wsBase.replaceFirst("^ws", "http");
            String logFile = System.getProperty("n2c.ogmios.log");
            logs = notBlank(logFile) ? () -> readQuietly(Path.of(logFile)) : null;
            System.out.println("[ogmios-e2e] external Ogmios at " + wsBase + ", socket " + externalSocket);
        } else {
            Path ipc = Files.createDirectories(dir.resolve("ipc"));
            Path config = Files.createDirectories(ipc.resolve("config"));
            for (String f : CONFIG_FILES) {
                try (InputStream in = getClass().getResourceAsStream(CONFIG_RESOURCE_DIR + f)) {
                    assertThat(in).as(CONFIG_RESOURCE_DIR + f).isNotNull();
                    Files.copy(in, config.resolve(f));
                }
                Files.setPosixFilePermissions(config.resolve(f), PosixFilePermissions.fromString("rw-r--r--"));
            }
            // the container may run as another user: it must reach the socket through these directories
            for (Path p : List.of(dir, ipc, config)) {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            server = startServer(ipc.resolve("node.socket"), golden);
            ogmios = new GenericContainer<>(DockerImageName.parse(OGMIOS_IMAGE))
                    .withFileSystemBind(ipc.toString(), "/ipc", BindMode.READ_WRITE)
                    .withCommand("--node-socket", "/ipc/node.socket", "--node-config", "/ipc/config/config.json",
                            "--host", "0.0.0.0", "--port", String.valueOf(OGMIOS_PORT))
                    .withExposedPorts(OGMIOS_PORT)
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
            ogmios.start();
            String hostPort = ogmios.getHost() + ":" + ogmios.getMappedPort(OGMIOS_PORT);
            httpBase = "http://" + hostPort;
            wsBase = "ws://" + hostPort;
            GenericContainer<?> c = ogmios;
            logs = c::getLogs;
        }

        awaitConnected(httpBase, Duration.ofSeconds(90));
        // anything Ogmios logged while the socket was not up yet (external mode) does not count
        int logMark = logs == null ? 0 : logs.get().length();

        JsonNode expected = OgmiosDriverPlan.driverResponses();
        List<String> mismatches = new ArrayList<>();
        int compared = 0;
        for (OgmiosDriverPlan.Group group : OgmiosDriverPlan.groups()) {
            if (group.stateConn() != null) golden.serveStateAsRecordedOn(group.stateConn());
            try (Rpc rpc = Rpc.open(http, wsBase)) {
                for (OgmiosDriverPlan.Call call : group.calls()) {
                    JsonNode answer = rpc.call(call.request());
                    JsonNode want = expected.get(call.name());
                    List<String> diffs = OgmiosDriverPlan.differences(want, answer,
                            OgmiosDriverPlan.EXCLUDED_FIELDS.getOrDefault(call.name(), Set.of()));
                    System.out.println("[ogmios-e2e] " + call.name() + ": " + (diffs.isEmpty() ? "same" : diffs.size() + " differences"));
                    diffs.forEach(d -> mismatches.add(call.name() + " " + d));
                    compared++;
                }
            }
            assertThat(health(httpBase).path("connectionStatus").asText())
                    .as("Ogmios still connected after " + group.name()).isEqualTo("connected");
        }

        assertThat(compared).isEqualTo(expected.size() - OgmiosDriverPlan.NOT_REPLAYED.size());
        assertThat(mismatches).as("answers that differ from Ogmios-on-cardano-node's").isEmpty();

        if (logs == null) {
            System.out.println("[ogmios-e2e] no Ogmios log (set -Dn2c.ogmios.log): reconnect check skipped");
        } else {
            String since = logs.get();
            since = since.length() >= logMark ? since.substring(logMark) : since;
            List<String> bad = since.lines().filter(l -> RECONNECT.matcher(l).find()).toList();
            assertThat(bad).as("Ogmios log lines showing a lost node connection").isEmpty();
        }
    }

    private LocalNodeServer startServer(Path socket, GoldenProviders golden) throws IOException {
        LocalNodeServer s = new LocalNodeServer(socket, GoldenProviders.MAGIC, golden.providers(executor));
        s.start();
        // Ogmios may run as another user (container, sidecar): connecting needs write permission on the socket
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rwxrwxrwx"));
        return s;
    }

    private JsonNode health(String httpBase) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(httpBase + "/health"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(r.body());
    }

    private void awaitConnected(String httpBase, Duration timeout) {
        String[] last = {"no answer"};
        boolean connected = Waits.within(timeout, Duration.ofSeconds(1), () -> {
            try {
                JsonNode h = health(httpBase);
                last[0] = h.toString();
                return "connected".equals(h.path("connectionStatus").asText());
            } catch (IOException e) {
                last[0] = e.toString();
                return false;
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        });
        if (!connected) {
            throw new AssertionError("Ogmios did not report connectionStatus connected within " + timeout + ": " + last[0]);
        }
    }

    /** {@code url} without trailing slashes; a plain scan, where a {@code /+$} regex backtracks on every slash run. */
    static String stripTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') end--;
        return url.substring(0, end);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String readQuietly(Path p) {
        try {
            return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the Ogmios log " + p + ": " + e, e);
        }
    }

    /** One Ogmios WebSocket; requests are sent one at a time, each answer read whole before the next request. */
    private static final class Rpc implements AutoCloseable, WebSocket.Listener {
        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        private StringBuilder partial = new StringBuilder();
        private WebSocket ws;

        static Rpc open(HttpClient http, String url) throws Exception {
            Rpc rpc = new Rpc();
            rpc.ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(30))
                    .buildAsync(URI.create(url), rpc).get(30, TimeUnit.SECONDS);
            return rpc;
        }

        JsonNode call(JsonNode request) throws Exception {
            ws.sendText(JSON.writeValueAsString(request), true).get(30, TimeUnit.SECONDS);
            Object got = inbox.poll(CALL_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if (got == null) throw new AssertionError("no answer to " + request.path("id").asText() + " in " + CALL_TIMEOUT);
            if (got instanceof Throwable t) throw new AssertionError("WebSocket failed during " + request.path("id").asText(), t);
            return JSON.readTree((String) got);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                inbox.add(partial.toString());
                partial = new StringBuilder();
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            inbox.add(new IllegalStateException("Ogmios closed the WebSocket: " + statusCode + " " + reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            inbox.add(error);
        }

        @Override
        public void close() {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS);
            } catch (Exception _) {
                ws.abort();
            }
        }
    }
}
