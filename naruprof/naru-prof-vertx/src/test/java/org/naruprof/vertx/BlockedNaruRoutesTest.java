package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * INTEGRATION-VERTX.md: the audited NARU implements 45 of the 69 application method/path pairs.
 * "Test that your relay forwards those requests and preserves NARU's actual refusal; report them
 * as blocked feature tests. Do not synthesize successful payloads."
 *
 * <p>Each of the 24 missing pairs goes through the full facade to a NARU stand-in that has no such
 * feature. The stand-in must receive exactly that method, path and query, and the browser must get
 * NARU's refusal unchanged (status, body, a NARU-only header). Passing proves only the relay; the
 * features themselves remain NARU blockers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BlockedNaruRoutesTest {
    /** The 24 missing pairs from the handoff, with concrete ids ({} → one segment, {*} → rest). */
    static Stream<String> missingPairs() {
        return Stream.of(
                "DELETE /api/custom-provider",
                "DELETE /api/plugins/notes/documents/markdown",
                "GET /api/claude-code",
                "GET /api/custom-provider",
                "GET /api/graph/costs",
                "GET /api/plugins",
                "GET /api/plugins/notes/assets/img/logo.png",
                "GET /api/plugins/notes/documents/markdown",
                "GET /api/search?q=fractions&q=halves",
                "GET /api/subscriptions",
                "GET /api/subscriptions/browser",
                "HEAD /api/plugins/notes/documents/markdown",
                "OPTIONS /api/plugins/notes/documents/markdown",
                "PATCH /api/custom-provider",
                "PATCH /api/plugins/notes/documents/markdown",
                "POST /api/chats/chat_1/artifact-ui",
                "POST /api/custom-provider",
                "POST /api/plugins",
                "POST /api/plugins/notes/call",
                "POST /api/plugins/notes/documents/markdown",
                "POST /api/subscriptions",
                "POST /api/subscriptions/browser",
                "PUT /api/plugins/notes",
                "PUT /api/plugins/notes/documents/markdown");
    }

    private static final String REFUSAL = "{\"error\":\"Not implemented\",\"code\":\"naru_feature_missing\"}";

    private Vertx vertx;
    private HttpServer naru;
    private VertxHttpServer facade;
    private HttpClient browser;
    private final Queue<String> received = new ConcurrentLinkedQueue<>();

    @BeforeAll
    void start() {
        vertx = Vertx.vertx();
        naru = vertx.createHttpServer().requestHandler(request -> request.body().onComplete(ignored -> {
            received.add(request.method().name() + " " + request.uri());
            request.response().setStatusCode(404)
                    .putHeader("content-type", "application/json")
                    .putHeader("x-naru-refusal", "feature-missing");
            if (request.method() == HttpMethod.HEAD) {
                // A HEAD answer announces the length of the body it would send, and sends none.
                request.response().putHeader("content-length", String.valueOf(REFUSAL.length())).end();
            } else {
                request.response().end(REFUSAL);
            }
        }));
        naru.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().join();
        VertxProperties properties = TestProperties.of(0, URI.create("http://127.0.0.1:" + naru.actualPort()),
                URI.create("http://127.0.0.1:1"), "profile-1");
        VertxRuntimeConfiguration assembly = new VertxRuntimeConfiguration();
        facade = new VertxHttpServer(vertx, properties,
                new DefaultPublicApplicationFacade(assembly.naruFacade(vertx, properties),
                        assembly.twinSummaryFacade(vertx, properties)),
                new PublicRequestTranslator(), new PublicResponseWriter());
        facade.start();
        // The browser side uses the JDK client, independent of the Vert.x stack under test.
        browser = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    void stop() {
        facade.stop();
        browser.close();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @ParameterizedTest(name = "blocked feature, relay only: {0}")
    @MethodSource("missingPairs")
    void forwardsTheRequestAndPreservesNarusRefusal(String pair) throws Exception {
        String method = pair.substring(0, pair.indexOf(' '));
        String uri = pair.substring(pair.indexOf(' ') + 1);
        boolean hasBody = List.of("POST", "PUT", "PATCH").contains(method);
        received.clear();

        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + facade.actualPort() + uri))
                .timeout(Duration.ofSeconds(10))
                .method(method, hasBody ? HttpRequest.BodyPublishers.ofString("{\"probe\":true}")
                        : HttpRequest.BodyPublishers.noBody())
                .header("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN)
                .header("X-Forwarded-Proto", "http")
                .header("Sec-Fetch-Site", "same-origin")
                .header("content-type", "application/json")
                .build();
        HttpResponse<String> response = browser.send(request, HttpResponse.BodyHandlers.ofString());
        String body = response.body();

        assertThat(received).as("NARU received the exact method, path and query").containsExactly(method + " " + uri);
        assertThat(response.statusCode()).as("NARU's status, not a synthesized one").isEqualTo(404);
        assertThat(response.headers().firstValue("x-naru-refusal")).hasValue("feature-missing");
        assertThat(body).isEqualTo(method.equals("HEAD") ? "" : REFUSAL);
    }
}
