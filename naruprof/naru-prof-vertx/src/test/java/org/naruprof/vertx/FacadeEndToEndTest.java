package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.fixture.ScriptedNaruPeer;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Full Vert.x stack (public server → facade → private NARU client) against a scripted NARU peer.
 * Each Vert.x instance stands for a separate process: public windows, the facade, and NARU.
 */
class FacadeEndToEndTest {
    private Vertx peerVertx;
    private Vertx facadeVertx;
    private Vertx windowVertx;
    private ScriptedNaruPeer peer;
    private VertxHttpServer server;
    private HttpClient windows;

    @BeforeEach
    void start() {
        peerVertx = Vertx.vertx();
        facadeVertx = Vertx.vertx();
        windowVertx = Vertx.vertx();
        peer = new ScriptedNaruPeer(peerVertx);
        startFacade(URI.create("http://127.0.0.1:" + peer.port()));
        windows = windowVertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(64));
    }

    private void startFacade(URI naruUrl) {
        VertxProperties properties = TestProperties.of(0, naruUrl, URI.create("http://127.0.0.1:1"), "profile-1");
        server = new VertxHttpServer(facadeVertx, properties,
                new DefaultPublicApplicationFacade(
                        new VertxRuntimeConfiguration().naruFacade(facadeVertx, properties),
                        () -> CompletableFuture.failedFuture(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "none"))),
                new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop();
        peer.close();
        windowVertx.close().toCompletionStage().toCompletableFuture().join();
        facadeVertx.close().toCompletionStage().toCompletableFuture().join();
        peerVertx.close().toCompletionStage().toCompletableFuture().join();
    }

    /** Milestone: detach one of two windows mid-lesson, reattach, both show one settled answer. */
    @Test
    void twoWindowsDisconnectReattachAndEachShowExactlyOneSettledAnswer() {
        Exchange created = exchange(HttpMethod.POST, "/api/chats", "{\"title\":\"Fractions\"}");
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.body()).isEqualTo("{\"id\":\"chat_1\",\"title\":\"Fractions\"}");

        Exchange admitted = exchange(HttpMethod.POST, "/api/chat",
                "{\"chatId\":\"chat_1\",\"input\":{\"type\":\"text\",\"text\":\"Why is 1/2 equal to 2/4?\"}}");
        assertThat(admitted.status()).isEqualTo(200);
        assertThat(admitted.body()).isEqualTo("{\"ok\":true}");

        Window windowA = open("/api/chats/chat_1/stream");
        Window windowB = open("/api/chats/chat_1/stream");
        await(() -> peer.turnSubscribers() == 2);

        peer.emitPartial("Halving both");
        await(() -> windowA.text().contains("Halving both") && windowB.text().contains("Halving both"));

        windowA.disconnect();
        // The upstream view is released, but the NARU-owned turn keeps running.
        await(() -> peer.turnSubscribers() == 1);
        assertThat(peer.turnActive()).isTrue();
        assertThat(peer.aborts()).isZero();

        peer.emitPartial("Halving both parts keeps the ratio");
        await(() -> windowB.text().contains("keeps the ratio"));

        Window windowA2 = open("/api/chats/chat_1/stream");
        await(() -> windowA2.text().contains("Halving both parts keeps the ratio"));
        assertThat(windowA.text()).doesNotContain("keeps the ratio");

        peer.settle("1/2 = 2/4 because both name the same ratio.");
        await(() -> windowA2.ended() && windowB.ended());

        for (Window window : List.of(windowA2, windowB)) {
            assertThat(count(window.text(), "\"type\":\"turn-settled\"")).isEqualTo(1);
            assertThat(count(window.text(), "1/2 = 2/4 because both name the same ratio.")).isEqualTo(1);
            assertThat(count(window.text(), "data: [DONE]\n\n")).isEqualTo(1);
            assertThat(window.text()).endsWith("data: [DONE]\n\n");
            assertThat(window.failed()).isFalse();
        }

        // Idle reattachment after settlement: settled sentinel only, no stale replay.
        Window late = open("/api/chats/chat_1/stream");
        await(late::ended);
        assertThat(late.text()).isEqualTo("data: {\"type\":\"turn-settled\"}\n\ndata: [DONE]\n\n");

        // Only the explicit action stops computation.
        assertThat(exchange(HttpMethod.POST, "/api/activity/abort", "{}").status()).isEqualTo(200);
        assertThat(peer.aborts()).isEqualTo(1);
    }

    @Test
    void overlappingAdmissionConflictPassesThroughUnchanged() {
        exchange(HttpMethod.POST, "/api/chat", "{\"chatId\":\"chat_1\"}");
        Exchange overlap = exchange(HttpMethod.POST, "/api/chat", "{\"chatId\":\"chat_1\"}");

        assertThat(overlap.status()).isEqualTo(409);
        assertThat(overlap.header("content-type")).isEqualTo("application/json");
        assertThat(overlap.body()).isEqualTo("{\"error\":\"A turn is already running for this chat.\"}");
    }

    @Test
    void relaysSseBytesExactlyAcrossUtf8AndSentinelSplits() {
        Window split = open("/api/split");
        await(split::ended);

        assertThat(split.bytes()).isEqualTo(
                "data: {\"text\":\"café\"}\n\n: keepalive\n\nevent: x\ndata: [DONE]\n\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(split.header("content-type")).isEqualTo("text/event-stream");
        assertThat(split.header("cache-control")).isEqualTo("no-cache, no-transform");
    }

    @Test
    void passesBinaryAndEmptyResponsesThrough() {
        Exchange binary = exchange(HttpMethod.GET, "/api/binary", null);
        Exchange empty = exchange(HttpMethod.GET, "/api/no-content", null);

        assertThat(binary.header("content-type")).isEqualTo("image/png");
        assertThat(binary.raw().getBytes())
                .containsExactly((byte) 0x89, 'P', 'N', 'G', 0, (byte) 0xFF);
        assertThat(empty.status()).isEqualTo(204);
        assertThat(empty.raw().length()).isZero();
        assertThat(empty.header("transfer-encoding")).isNull();
    }

    @Test
    void upstreamFailureAfterHeadersIsATransportFailureNotACleanEnd() {
        Window window = open("/api/fail-after-headers");
        await(() -> window.failed() || window.ended());

        assertThat(window.status()).isEqualTo(200);
        assertThat(window.text()).isEqualTo("data: {\"type\":\"partial\"}\n\n");
        assertThat(window.failed()).as("truncated stream must not look complete").isTrue();
    }

    @Test
    void unreachableNaruBeforeHeadersIsAClearUnavailableResponse() throws Exception {
        server.stop();
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        startFacade(URI.create("http://127.0.0.1:" + closedPort));

        Exchange response = exchange(HttpMethod.GET, "/api/settings", null);

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.header("content-type")).isEqualTo("application/json");
        assertThat(new JsonObject(response.body()).getString("code")).isEqualTo("naru_unavailable");
    }

    @Test
    void callerLeavingBeforePeerHeadersReleasesTheUpstreamRequest() {
        Window window = open("/api/hang");
        await(() -> peer.lastUri() != null && peer.lastUri().equals("/api/hang"));

        window.disconnect();

        await(() -> peer.hangingClosed() == 1);
    }

    @Test
    void longLivedStreamsFromManyWindowsDoNotStarveOtherRequests() {
        List<Window> streams = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            streams.add(open("/api/events"));
        }
        await(() -> peer.eventSubscribers() == 12);

        long started = System.nanoTime();
        Exchange other = exchange(HttpMethod.POST, "/api/chats", "{\"title\":\"Still responsive\"}");
        assertThat(other.status()).isEqualTo(200);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_000);

        streams.forEach(Window::disconnect);
        await(() -> peer.eventSubscribers() == 0);
    }

    @Test
    void privateHopReplacesTheCallerCredentialAndCarriesTheOriginalPublicContext() {
        RequestOptions options = authorized(HttpMethod.GET, "/api/echo?q=a+b&q=c%2Fd&flag&e=%zz")
                .putHeader("Host", "learn.localhost:8080")
                .putHeader("Origin", "http://learn.localhost:8080")
                .putHeader("Sec-Fetch-Site", "same-origin")
                .putHeader("x-learnharness-subscriptions", "1")
                .putHeader("x-forwarded-proto", "https")
                .putHeader("x-forwarded-for", "203.0.113.9")
                .putHeader("connection", "keep-alive, x-hop")
                .putHeader("x-hop", "drop-me")
                .putHeader("x-trace", "keep-me");
        Exchange echo = send(options, null);

        assertThat(echo.status()).isEqualTo(200);
        // Raw query forwarded byte for byte, including the malformed escape (NARU's decision).
        assertThat(new JsonObject(echo.body()).getString("uri")).isEqualTo("/api/echo?q=a+b&q=c%2Fd&flag&e=%zz");
        var headers = peer.lastHeaders();
        assertThat(headers.getAll("authorization")).containsExactly("Bearer " + TestProperties.NARU_TOKEN);
        // Original public context for the ported handler checks.
        assertThat(headers.get("host")).isEqualTo("learn.localhost:8080");
        assertThat(headers.get("origin")).isEqualTo("http://learn.localhost:8080");
        assertThat(headers.get("sec-fetch-site")).isEqualTo("same-origin");
        assertThat(headers.get("x-learnharness-subscriptions")).isEqualTo("1");
        assertThat(headers.get("x-forwarded-proto")).as("trusted: came from the gateway").isEqualTo("https");
        // Untrusted forwarding metadata and hop-by-hop headers are dropped.
        assertThat(headers.get("x-forwarded-for")).isNull();
        assertThat(headers.get("x-hop")).isNull();
        assertThat(headers.get("transfer-encoding")).as("bodyless GET stays bodyless").isNull();
        assertThat(headers.get("x-trace")).isEqualTo("keep-me");
        assertThat(headers.get("x-request-id")).isNotBlank();
        assertThat(echo.header("x-request-id")).isEqualTo(headers.get("x-request-id"));
    }

    // ---------------------------------------------------------------- helpers

    private RequestOptions authorized(HttpMethod method, String uri) {
        return new RequestOptions()
                .setMethod(method)
                .setHost("127.0.0.1")
                .setPort(server.actualPort())
                .setURI(uri)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
    }

    private Exchange exchange(HttpMethod method, String uri, String body) {
        RequestOptions options = authorized(method, uri);
        if (body != null) {
            options.putHeader("content-type", "application/json");
        }
        return send(options, body);
    }

    private Exchange send(RequestOptions options, String body) {
        CompletableFuture<Exchange> result = new CompletableFuture<>();
        windows.request(options)
                .compose(request -> body == null ? request.send() : request.send(body))
                .compose(response -> response.body().map(payload -> new Exchange(
                        response.statusCode(), headerMap(response), payload)))
                .onSuccess(result::complete)
                .onFailure(result::completeExceptionally);
        return result.orTimeout(5, TimeUnit.SECONDS).join();
    }

    private Window open(String uri) {
        Window window = new Window();
        windows.request(authorized(HttpMethod.GET, uri))
                .onSuccess(request -> {
                    window.request = request;
                    request.response().onSuccess(window::attach).onFailure(error -> window.failed = true);
                    request.end();
                })
                .onFailure(error -> window.failed = true);
        await(() -> window.request != null);
        return window;
    }

    private static Map<String, String> headerMap(HttpClientResponse response) {
        Map<String, String> headers = new java.util.HashMap<>();
        response.headers().forEach(entry -> headers.putIfAbsent(entry.getKey().toLowerCase(), entry.getValue()));
        return headers;
    }

    private static int count(String text, String needle) {
        Matcher matcher = Pattern.compile(Pattern.quote(needle)).matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 5s");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
    }

    private record Exchange(int status, Map<String, String> headers, Buffer raw) {
        String body() {
            return raw.toString(StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.get(name);
        }
    }

    /** One renderer window's view of a streamed response. */
    private static final class Window {
        private volatile io.vertx.core.http.HttpClientRequest request;
        private volatile HttpClientResponse response;
        private final Buffer received = Buffer.buffer();
        private volatile boolean ended;
        private volatile boolean failed;

        private void attach(HttpClientResponse value) {
            response = value;
            value.handler(chunk -> {
                synchronized (received) {
                    received.appendBuffer(chunk);
                }
            });
            value.endHandler(ignored -> ended = true);
            value.exceptionHandler(error -> failed = true);
        }

        String text() {
            return new String(bytes(), StandardCharsets.UTF_8);
        }

        byte[] bytes() {
            synchronized (received) {
                return received.getBytes();
            }
        }

        int status() {
            return response == null ? -1 : response.statusCode();
        }

        String header(String name) {
            return response == null ? null : response.getHeader(name);
        }

        boolean ended() {
            return ended;
        }

        boolean failed() {
            return failed;
        }

        void disconnect() {
            request.connection().close();
        }
    }
}
