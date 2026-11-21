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
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;

class TwinHttpClientTest {
    private Vertx vertx;
    private io.vertx.core.http.HttpClient client;
    private HttpServer server;
    private volatile int status;
    private volatile String body;

    @BeforeEach
    void startPeer() {
        vertx = Vertx.vertx();
        status = 200;
        body = "{\"profileId\":\"profile-1\",\"sequence\":\"3\",\"teachingSessions\":\"1\","
                + "\"practiceSessions\":\"1\",\"propositions\":\"2\",\"reasoningChains\":\"1\"}";
        server = vertx.createHttpServer().requestHandler(request -> {
            assertThat(request.path()).isEqualTo("/internal/v1/profiles/profile-1/summary");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer twin-secret");
            request.response().setStatusCode(status).end(body);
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
    void mapsTwinUnavailableStatus() {
        status = 503;
        body = "{\"code\":\"twin_unavailable\"}";

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(PeerFailure.class)
                .hasRootCauseMessage("Twin unavailable: {\"code\":\"twin_unavailable\"}");
    }

    @Test
    void mapsMissingProfileStatus() {
        status = 404;
        body = "{\"code\":\"twin_missing\"}";

        assertThatThrownBy(() -> client().summary().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(PeerFailure.class)
                .hasRootCauseMessage("Twin profile missing: {\"code\":\"twin_missing\"}");
    }

    private TwinHttpClient client() {
        client = vertx.createHttpClient();
        return new TwinHttpClient(client, new VertxProperties(
                    8081,
                    "127.0.0.1",
                    URI.create("http://127.0.0.1:8082"),
                    URI.create("http://127.0.0.1:" + server.actualPort()),
                    "profile-1",
                    "twin-secret"));
    }
}
