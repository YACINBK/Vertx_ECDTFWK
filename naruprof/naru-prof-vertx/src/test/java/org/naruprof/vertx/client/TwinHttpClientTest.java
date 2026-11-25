package org.naruprof.vertx.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.net.URI;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.contract.error.PeerFailure;

class TwinHttpClientTest {
    private Vertx vertx;
    private io.vertx.core.http.HttpClient client;
    private HttpServer server;
    private volatile int status;
    private volatile String body;
    private volatile boolean hang;
    private volatile boolean resetAfterRequest;
    private volatile String contentType;
    private final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void startPeer() {
        vertx = Vertx.vertx();
        status = 200;
        body = "{\"profileId\":\"profile-1\",\"sequence\":\"3\",\"teachingSessions\":\"1\","
                + "\"practiceSessions\":\"1\",\"propositions\":\"2\",\"reasoningChains\":\"1\"}";
        server = vertx.createHttpServer().requestHandler(request -> {
            assertThat(request.path()).isEqualTo("/internal/v1/profiles/profile-1/summary");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer twin-secret");
            requests.incrementAndGet();
            if (resetAfterRequest) {
                request.connection().close();
            } else if (!hang) {
                if (contentType != null) {
                    request.response().putHeader("content-type", contentType);
                }
                request.response().setStatusCode(status).end(body);
            }
        });
        server.listen(0).toCompletionStage().toCompletableFuture().join();
    }

    @AfterEach
    void stopPeer() {
        server.close().toCompletionStage().toCompletableFuture().join();
        client.close().toCompletionStage().toCompletableFuture().join();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void readsAndValidatesConfiguredProfileSummary() throws Exception {
        TwinHttpClient client = client();

        assertThat(client.summary().toCompletableFuture().get())
                .extracting("profileId", "sequence", "propositions")
                .containsExactly("profile-1", "3", "2");
    }

    @Test
    void keepsTheTwinsExactBytesAndContentType() throws Exception {
        body = "{\"sequence\":\"3\",\"profileId\":\"profile-1\",\"teachingSessions\":\"1\","
                + "\"practiceSessions\":\"1\",\"propositions\":\"2\",\"reasoningChains\":\"1\",\"extra\":true}";
        contentType = "application/json;charset=UTF-8";

        var summary = client().summary().toCompletableFuture().get();

        assertThat(summary.body()).isEqualTo(body);
        assertThat(summary.contentType()).isEqualTo("application/json;charset=UTF-8");
    }

    @Test
    void doesNotRetryOnceTheRequestReachedTheTwin() {
        resetAfterRequest = true;

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .hasCauseInstanceOf(PeerFailure.class)
                .satisfies(error -> assertThat(((PeerFailure) error.getCause()).kind())
                        .isEqualTo(PeerFailure.Kind.UNAVAILABLE));
        assertThat(requests.get()).as("connected attempts").isEqualTo(1);
    }

    @Test
    void mapsTwinUnavailableStatus() {
        status = 503;
        body = "{\"code\":\"twin_unavailable\"}";

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(PeerFailure.class)
                .hasRootCauseMessage("twin_unavailable");
    }

    @Test
    void mapsMissingProfileStatus() {
        status = 404;
        body = "{\"code\":\"twin_missing\"}";

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(PeerFailure.class)
                .hasRootCauseMessage("twin_missing");
    }

    @Test
    void rejectsASummaryForADifferentProfile() {
        body = body.replace("profile-1", "profile-2");

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .hasCauseInstanceOf(PeerFailure.class)
                .satisfies(error -> assertThat(((PeerFailure) error.getCause()).kind())
                        .isEqualTo(PeerFailure.Kind.INVALID_RESPONSE));
    }

    @Test
    void boundsAStuckTwinWithTheConfiguredDeadline() {
        hang = true;
        long started = System.nanoTime();

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .hasCauseInstanceOf(PeerFailure.class)
                .satisfies(error -> assertThat(((PeerFailure) error.getCause()).kind())
                        .isEqualTo(PeerFailure.Kind.DEADLINE_EXCEEDED));
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .isLessThan(2_000);
    }

    @Test
    void opensTheCircuitAfterRepeatedTransportFailuresAndProbesAfterCooldown() throws Exception {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        client = vertx.createHttpClient();
        TwinHttpClient twin = new TwinHttpClient(vertx, client, TestProperties.of(8081,
                URI.create("http://127.0.0.1:8082"), URI.create("http://127.0.0.1:" + closedPort), "profile-1"));

        // fastPeers(): threshold 2, open for 300 ms.
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> twin.summary().toCompletableFuture().join())
                    .hasRootCauseInstanceOf(java.net.ConnectException.class);
        }
        assertThatThrownBy(() -> twin.summary().toCompletableFuture().join())
                .hasCauseInstanceOf(PeerFailure.class)
                .hasRootCauseMessage("Twin circuit open");

        Thread.sleep(350);
        assertThatThrownBy(() -> twin.summary().toCompletableFuture().join())
                .as("half-open probe reaches the peer again")
                .hasRootCauseInstanceOf(java.net.ConnectException.class);
    }

    @Test
    void twinAnswersDoNotTripTheBreaker() {
        status = 503;
        body = "{\"code\":\"twin_unavailable\"}";
        TwinHttpClient twin = client();
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThatThrownBy(() -> twin.summary().toCompletableFuture().join())
                    .hasRootCauseMessage("twin_unavailable");
        }
    }

    private TwinHttpClient client() {
        client = vertx.createHttpClient();
        return new TwinHttpClient(vertx, client, TestProperties.of(
                8081,
                URI.create("http://127.0.0.1:8082"),
                URI.create("http://127.0.0.1:" + server.actualPort()),
                "profile-1"));
    }
}
