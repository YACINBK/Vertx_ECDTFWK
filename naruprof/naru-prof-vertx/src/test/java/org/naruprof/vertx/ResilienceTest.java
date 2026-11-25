package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.AdditionalAnswers.delegatesTo;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.client.NaruHttpClient;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.fixture.ScriptedNaruPeer;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Phase 4 (approved 2026-11-25): NARU breaker and safe-read retry, per-route header deadline,
 * outage isolation (NARU down / twin down / both), graceful shutdown. Peer calls are counted by
 * wrapping the real HTTP client; nothing else about the network is faked.
 */
class ResilienceTest {
    private Vertx peerVertx;
    private Vertx facadeVertx;
    private Vertx clientVertx;
    private ScriptedNaruPeer peer;
    private VertxHttpServer server;
    private HttpClient client;
    private HttpClient naruTransport;

    @BeforeEach
    void start() {
        peerVertx = Vertx.vertx();
        facadeVertx = Vertx.vertx();
        clientVertx = Vertx.vertx();
        peer = new ScriptedNaruPeer(peerVertx);
        client = clientVertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(64));
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        peer.close();
        clientVertx.close().toCompletionStage().toCompletableFuture().join();
        facadeVertx.close().toCompletionStage().toCompletableFuture().join();
        peerVertx.close().toCompletionStage().toCompletableFuture().join();
    }

    /** Fast Phase 4 settings: breaker threshold 5, open 300 ms; header deadline 300 ms; grace 3 s. */
    private VertxProperties properties(URI naru, URI twin) {
        return properties(naru, twin, Duration.ofMillis(300));
    }

    private VertxProperties properties(URI naru, URI twin, Duration headerDeadline) {
        VertxProperties base = TestProperties.of(0, naru, twin, "profile-1");
        VertxProperties.Peers fast = base.peers();
        VertxProperties.Peers peers = new VertxProperties.Peers(fast.naruConnectTimeout(), fast.naruMaxConnections(),
                fast.naruKeepAliveTimeout(), fast.twinDeadline(), fast.twinMaxConnections(), fast.twinBreakerFailureThreshold(),
                fast.twinBreakerOpenDuration(), fast.uploadRefusalGrace(), 5, Duration.ofMillis(300), headerDeadline,
                Duration.ofSeconds(3));
        return new VertxProperties(0, "127.0.0.1", naru, twin, "profile-1", base.security(), peers, false);
    }

    /** The real stack; the NARU transport is the real client wrapped so calls can be counted/stubbed. */
    private void startFacade(URI naru, URI twin) {
        startFacade(naru, twin, Duration.ofMillis(300));
    }

    private void startFacade(URI naru, URI twin, Duration headerDeadline) {
        VertxProperties properties = properties(naru, twin, headerDeadline);
        HttpClient real = facadeVertx.createHttpClient(new HttpClientOptions().setConnectTimeout(500),
                new PoolOptions().setHttp1MaxSize(64));
        naruTransport = mock(HttpClient.class, delegatesTo(real));
        server = new VertxHttpServer(facadeVertx, properties,
                new DefaultPublicApplicationFacade(new NaruHttpClient(naruTransport, properties),
                        new VertxRuntimeConfiguration().twinSummaryFacade(facadeVertx, properties)),
                new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
    }

    private URI peerUri() {
        return URI.create("http://127.0.0.1:" + peer.port());
    }

    private static URI closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
    }

    private long naruCalls() {
        return mockingDetails(naruTransport).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("request")).count();
    }

    /** First {@code failures} connection attempts fail as if NARU were unreachable; then real. */
    private void failFirstConnections(int failures) {
        HttpClient real = facadeVertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(64));
        int[] remaining = {failures};
        // doAnswer form: stubbing a delegating mock with when(...) would call the real client with null.
        doAnswer(call -> {
            if (remaining[0]-- > 0) {
                return Future.<HttpClientRequest>failedFuture(new ConnectException("Connection refused (fixture)"));
            }
            return real.request((RequestOptions) call.getArgument(0));
        }).when(naruTransport).request(any(RequestOptions.class));
    }

    // ------------------------------------------------------------------ retry

    @Test
    void safeReadIsRetriedOnceWhenNoConnectionCouldBeMade() {
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"));
        failFirstConnections(1);
        Reply reply = send(HttpMethod.GET, "/api/echo?retry=1", null);
        assertThat(reply.status).isEqualTo(200);
        assertThat(naruCalls()).isEqualTo(2);
    }

    @Test
    void mutationsAreNeverRetried() {
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"));
        failFirstConnections(1);
        Reply reply = send(HttpMethod.POST, "/api/chats", "{\"title\":\"once\"}");
        assertThat(reply.status).isEqualTo(503);
        assertThat(new JsonObject(reply.body).getString("code")).isEqualTo("naru_unavailable");
        assertThat(naruCalls()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ breaker

    @Test
    void breakerOpensAfterConsecutiveTransportFailuresFailsFastAndRecoversThroughOneProbe() {
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"));
        failFirstConnections(5);
        for (int attempt = 0; attempt < 5; attempt++) {
            assertThat(send(HttpMethod.POST, "/api/chats", "{\"title\":\"x\"}").status).isEqualTo(503);
        }
        assertThat(naruCalls()).isEqualTo(5);

        long started = System.nanoTime();
        Reply open = send(HttpMethod.POST, "/api/chats", "{\"title\":\"x\"}");
        assertThat(open.status).isEqualTo(503);
        assertThat(new JsonObject(open.body).getString("code")).isEqualTo("naru_unavailable");
        assertThat(naruCalls()).as("an open breaker does not contact NARU").isEqualTo(5);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(200);

        sleep(350);
        assertThat(send(HttpMethod.POST, "/api/chats", "{\"title\":\"probe\"}").status).as("half-open probe").isEqualTo(200);
        assertThat(send(HttpMethod.POST, "/api/chats", "{\"title\":\"closed\"}").status).isEqualTo(200);
        assertThat(naruCalls()).isEqualTo(7);
    }

    @Test
    void httpAnswersAndMidStreamFailuresNeverOpenTheBreaker() {
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"));
        for (int attempt = 0; attempt < 8; attempt++) {
            Reply answer = send(HttpMethod.GET, "/api/answer-503", null);
            assertThat(answer.status).isEqualTo(503);
            assertThat(new JsonObject(answer.body).getString("code")).as("NARU's own answer passes through")
                    .isEqualTo("models_not_configured");
        }
        for (int attempt = 0; attempt < 6; attempt++) {
            openAndAwaitEnd("/api/fail-after-headers");
        }
        assertThat(naruCalls()).as("every request still reached NARU").isEqualTo(14);
        assertThat(send(HttpMethod.POST, "/api/chats", "{\"title\":\"still fine\"}").status).isEqualTo(200);
    }

    // ------------------------------------------------------------------ deadline

    @Test
    void quickRoutesGetTheHeaderDeadlineLongRoutesDoNot() {
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"));
        long started = System.nanoTime();
        Reply quick = send(HttpMethod.GET, "/api/hang", null);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(quick.status).isEqualTo(503);
        assertThat(new JsonObject(quick.body).getString("code")).isEqualTo("naru_unavailable");
        assertThat(elapsed).as("answered at the 300 ms deadline").isBetween(250L, 2_000L);
        await(() -> peer.hangingClosed() == 1, 5);

        CompletableFuture<Reply> longCall = sendAsync(HttpMethod.POST, "/api/plugins/slow/call", "{\"operation\":\"x\"}");
        sleep(1_000);
        assertThat(longCall).as("a long route is not cut at the quick-route deadline").isNotDone();
    }

    // ------------------------------------------------------------------ outages

    @Test
    void twinOutageNeverTouchesLearningRoutes() throws Exception {
        startFacade(peerUri(), closedPort());
        List<CompletableFuture<Reply>> twins = new ArrayList<>();
        List<Long> chatMillis = new ArrayList<>();
        for (int round = 0; round < 30; round++) {
            twins.add(sendAsync(HttpMethod.GET, "/api/naruprof/twin/summary", null));
            long started = System.nanoTime();
            assertThat(send(HttpMethod.POST, "/api/chats", "{\"title\":\"learning goes on\"}").status).isEqualTo(200);
            chatMillis.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
        for (CompletableFuture<Reply> twin : twins) {
            Reply reply = twin.orTimeout(10, TimeUnit.SECONDS).join();
            assertThat(reply.status).isEqualTo(503);
            assertThat(reply.body).isEqualTo("{\"code\":\"twin_unavailable\"}");
        }
        chatMillis.sort(Long::compare);
        assertThat(chatMillis.get(28)).as("learning p95 (ms) during a twin outage").isLessThan(200);
    }

    @Test
    void naruOutageLeavesTheTwinReadableAndBothDownKeepTheDocumentedCodes() throws Exception {
        startFacade(closedPort(), closedPort());
        Reply chat = send(HttpMethod.POST, "/api/chats", "{\"title\":\"x\"}");
        Reply twin = send(HttpMethod.GET, "/api/naruprof/twin/summary", null);
        assertThat(chat.status).isEqualTo(503);
        assertThat(new JsonObject(chat.body).getString("code")).isEqualTo("naru_unavailable");
        assertThat(twin.status).isEqualTo(503);
        assertThat(twin.body).isEqualTo("{\"code\":\"twin_unavailable\"}");
        assertThat(send(HttpMethod.GET, "/internal/health/live", null).status).isEqualTo(200);
        assertThat(send(HttpMethod.GET, "/internal/health/ready", null).status)
                .as("Vert.x readiness = its listener and route table (contract), not its peers").isEqualTo(200);
    }

    // ------------------------------------------------------------------ graceful shutdown

    @Test
    void gracefulShutdownFinishesFiniteRequestsRefusesNewOnesAndResetsStreams() throws Exception {
        // Production-like 30 s quick-route deadline: the 800 ms request must not be cut by it.
        startFacade(peerUri(), URI.create("http://127.0.0.1:1"), Duration.ofSeconds(30));
        int port = server.actualPort();
        EventStream events = openEvents();
        CompletableFuture<Reply> inFlight = sendAsync(HttpMethod.GET, "/api/slow?ms=800", null);
        await(() -> peer.lastUri() != null && peer.lastUri().startsWith("/api/slow"), 5);

        long started = System.nanoTime();
        CompletableFuture<Void> stopping = CompletableFuture.runAsync(server::stop);
        sleep(150);
        assertThat(sendTo(port, HttpMethod.GET, "/internal/health/ready", null).status).isEqualTo(503);
        Reply refused = sendTo(port, HttpMethod.GET, "/api/settings", null);
        assertThat(refused.status).isEqualTo(503);
        assertThat(new JsonObject(refused.body).getString("code")).isEqualTo("facade_shutting_down");
        assertThat(refused.connection).isEqualTo("close");

        Reply finished = inFlight.orTimeout(5, TimeUnit.SECONDS).join();
        assertThat(finished.status).as("an in-flight finite request completes during the drain").isEqualTo(200);
        stopping.orTimeout(10, TimeUnit.SECONDS).join();
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).as("the drain waits for finite work, not for the open stream").isBetween(500L, 2_900L);
        await(() -> events.failed || events.ended, 5);
        server = null; // already stopped
    }

    // ------------------------------------------------------------------ helpers

    private record Reply(int status, String body, String connection) {
    }

    private Reply send(HttpMethod method, String uri, String json) {
        return sendAsync(method, uri, json).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private Reply sendTo(int port, HttpMethod method, String uri, String json) {
        return request(port, method, uri, json).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private CompletableFuture<Reply> sendAsync(HttpMethod method, String uri, String json) {
        return request(server.actualPort(), method, uri, json);
    }

    private CompletableFuture<Reply> request(int port, HttpMethod method, String uri, String json) {
        RequestOptions options = new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(port).setURI(uri)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
        if (json != null) {
            options.putHeader("content-type", "application/json");
        }
        return client.request(options)
                .compose(request -> json == null ? request.send() : request.send(json))
                .compose(response -> response.body().map(body -> new Reply(response.statusCode(), body.toString(),
                        response.getHeader("connection"))))
                .toCompletionStage().toCompletableFuture();
    }

    private static final class EventStream {
        volatile boolean ended;
        volatile boolean failed;
    }

    private EventStream openEvents() {
        EventStream stream = new EventStream();
        CompletableFuture<Void> opened = new CompletableFuture<>();
        client.request(new RequestOptions().setMethod(HttpMethod.GET).setHost("127.0.0.1").setPort(server.actualPort())
                        .setURI("/api/events").putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN))
                .onSuccess(request -> {
                    request.response().onSuccess(response -> {
                        response.handler(ignored -> { });
                        response.endHandler(ignored -> stream.ended = true);
                        response.exceptionHandler(ignored -> stream.failed = true);
                        opened.complete(null);
                    }).onFailure(opened::completeExceptionally);
                    request.connection().closeHandler(ignored -> stream.failed = stream.failed || !stream.ended);
                    request.end();
                }).onFailure(opened::completeExceptionally);
        opened.orTimeout(10, TimeUnit.SECONDS).join();
        return stream;
    }

    private void openAndAwaitEnd(String uri) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        client.request(new RequestOptions().setMethod(HttpMethod.GET).setHost("127.0.0.1").setPort(server.actualPort())
                        .setURI(uri).putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN))
                .onSuccess(request -> {
                    request.response().onSuccess(response -> {
                        response.handler(ignored -> { });
                        response.endHandler(ignored -> done.complete(null));
                        response.exceptionHandler(ignored -> done.complete(null));
                    }).onFailure(ignored -> done.complete(null));
                    request.end();
                }).onFailure(ignored -> done.complete(null));
        done.orTimeout(10, TimeUnit.SECONDS).join();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void await(BooleanSupplier condition, int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + seconds + "s");
            }
            sleep(10);
        }
    }
}
