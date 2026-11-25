package org.naruprof.vertx.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;

/** Public boundary: hop authentication and the ported LearnHarness desktop/browser policy. */
class PublicAccessPolicyTest {
    private final Vertx vertx = Vertx.vertx();
    private final List<FacadeRequest> forwarded = new CopyOnWriteArrayList<>();
    private VertxHttpServer server;
    private HttpClient client;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void refusesCallersWithoutAServiceCredential() {
        start(TestProperties.browserSecurity(List.of()));

        Result missing = send(request(HttpMethod.GET, "/api/settings"));
        Result wrong = send(request(HttpMethod.GET, "/api/settings").putHeader("Authorization", "Bearer guess"));

        assertThat(missing.status()).isEqualTo(401);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(missing.cacheControl()).isEqualTo("no-store");
        assertThat(forwarded).isEmpty();
    }

    @Test
    void limitsTheRendererCredentialToServerRenderedReads() {
        start(TestProperties.browserSecurity(List.of()));

        assertThat(send(renderer(HttpMethod.GET, "/api/settings")).status()).isEqualTo(200);
        assertThat(send(renderer(HttpMethod.GET, "/api/themes")).status()).isEqualTo(200);
        assertThat(send(renderer(HttpMethod.GET, "/api/chats/chat_1")).status()).isEqualTo(200);
        assertThat(send(renderer(HttpMethod.POST, "/api/chat")).status()).isEqualTo(403);
        assertThat(send(renderer(HttpMethod.GET, "/api/keys")).status()).isEqualTo(403);
        assertThat(send(renderer(HttpMethod.GET, "/api/chats/chat_1/stream")).status()).isEqualTo(403);
        assertThat(forwarded).hasSize(3);
    }

    @Test
    void browserModeRefusesUnlistedHostNames() {
        start(TestProperties.browserSecurity(List.of("learn.example")));

        Result rebinding = send(gateway(HttpMethod.GET, "/api/settings").putHeader("Host", "attacker.example"));
        Result listed = send(gateway(HttpMethod.GET, "/api/settings").putHeader("Host", "LEARN.example:8080"));
        Result localhost = send(gateway(HttpMethod.GET, "/api/settings").putHeader("Host", "app.localhost:8080"));
        Result ipv6 = send(gateway(HttpMethod.GET, "/api/settings").putHeader("Host", "[::1]:8080"));

        assertThat(rebinding.status()).isEqualTo(403);
        assertThat(rebinding.error()).isEqualTo(PublicAccessPolicy.HOST_REFUSAL);
        assertThat(listed.status()).isEqualTo(200);
        assertThat(localhost.status()).isEqualTo(200);
        assertThat(ipv6.status()).isEqualTo(200);
    }

    @Test
    void browserModeRefusesCrossSiteWritesButAllowsSameOriginAndNonBrowserWrites() {
        start(TestProperties.browserSecurity(List.of()));
        String sameOrigin = "http://127.0.0.1:8080";

        Result crossOrigin = send(gateway(HttpMethod.POST, "/api/chats")
                .putHeader("Host", "127.0.0.1:8080").putHeader("Origin", "http://evil.example"));
        Result crossSite = send(gateway(HttpMethod.POST, "/api/chats")
                .putHeader("Host", "127.0.0.1:8080").putHeader("Sec-Fetch-Site", "cross-site"));
        Result same = send(gateway(HttpMethod.POST, "/api/chats")
                .putHeader("Host", "127.0.0.1:8080").putHeader("Origin", sameOrigin)
                .putHeader("Sec-Fetch-Site", "same-origin"));
        Result https = send(gateway(HttpMethod.POST, "/api/chats")
                .putHeader("Host", "127.0.0.1").putHeader("X-Forwarded-Proto", "https")
                .putHeader("Origin", "https://127.0.0.1"));
        Result nonBrowser = send(gateway(HttpMethod.DELETE, "/api/chats/chat_1").putHeader("Host", "127.0.0.1:8080"));
        Result crossSiteRead = send(gateway(HttpMethod.GET, "/api/chats")
                .putHeader("Host", "127.0.0.1:8080").putHeader("Origin", "http://evil.example"));

        assertThat(crossOrigin.status()).isEqualTo(403);
        assertThat(crossOrigin.error()).isEqualTo(PublicAccessPolicy.CROSS_SITE_REFUSAL);
        assertThat(crossSite.status()).isEqualTo(403);
        assertThat(same.status()).isEqualTo(200);
        assertThat(https.status()).isEqualTo(200);
        assertThat(nonBrowser.status()).isEqualTo(200);
        assertThat(crossSiteRead.status()).isEqualTo(200);
    }

    @Test
    void desktopModeRequiresTheWindowCapabilityOnEveryRouteIncludingStreamedDocuments() {
        start(TestProperties.desktopSecurity());

        Result missing = send(gateway(HttpMethod.GET, "/api/settings"));
        Result wrong = send(gateway(HttpMethod.GET, "/api/settings").putHeader("x-learnharness-desktop", "x".repeat(64)));
        Result documents = send(gateway(HttpMethod.POST, "/api/plugins/notes/documents/markdown"));
        Result trusted = send(gateway(HttpMethod.GET, "/api/settings")
                .putHeader("x-learnharness-desktop", TestProperties.DESKTOP_SECRET));

        assertThat(missing.status()).isEqualTo(403);
        assertThat(missing.error()).isEqualTo(PublicAccessPolicy.DESKTOP_REFUSAL);
        assertThat(wrong.status()).isEqualTo(403);
        assertThat(documents.status()).isEqualTo(403);
        assertThat(trusted.status()).isEqualTo(200);
        assertThat(forwarded).hasSize(1);
    }

    @Test
    void desktopModeWithAShortSecretRefusesEverything() {
        start(new VertxProperties.Security(TestProperties.GATEWAY_TOKEN, TestProperties.RENDERER_TOKEN,
                TestProperties.NARU_TOKEN, TestProperties.TWIN_TOKEN, "short", false, List.of()));

        assertThat(send(gateway(HttpMethod.GET, "/api/settings").putHeader("x-learnharness-desktop", "short"))
                .status()).isEqualTo(403);
    }

    @Test
    void browserContextIsReconstructedOnlyForTheGateway() {
        start(TestProperties.browserSecurity(List.of()));
        String[] context = {"X-Forwarded-Proto", "https", "Origin", "http://localhost", "Sec-Fetch-Site", "same-origin",
                "Sec-Fetch-Mode", "cors", "x-learnharness-client", "renderer"};

        send(withHeaders(gateway(HttpMethod.GET, "/api/settings"), context));
        send(withHeaders(renderer(HttpMethod.GET, "/api/settings"), context).putHeader("Accept", "application/json"));

        assertThat(forwarded).hasSize(2);
        for (int index = 0; index < context.length; index += 2) {
            assertThat(header(forwarded.get(0), context[index])).as("gateway keeps %s", context[index])
                    .isEqualTo(context[index + 1]);
            assertThat(header(forwarded.get(1), context[index])).as("renderer drops %s", context[index]).isNull();
        }
        assertThat(header(forwarded.get(1), "accept")).as("ordinary headers still pass").isNotNull();
    }

    private static RequestOptions withHeaders(RequestOptions options, String... pairs) {
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            options.putHeader(pairs[index], pairs[index + 1]);
        }
        return options;
    }

    private static String header(FacadeRequest request, String name) {
        return request.headers().stream()
                .filter(value -> value.name().equalsIgnoreCase(name))
                .map(org.naruprof.vertx.contract.transport.Header::value)
                .findFirst().orElse(null);
    }

    @Test
    void twinSummaryIsProtectedAndReadOnly() {
        start(TestProperties.browserSecurity(List.of()));

        assertThat(send(request(HttpMethod.GET, "/api/naruprof/twin/summary")).status()).isEqualTo(401);
        Result post = send(gateway(HttpMethod.POST, "/api/naruprof/twin/summary"));
        assertThat(post.status()).isEqualTo(405);
        assertThat(send(gateway(HttpMethod.GET, "/api/naruprof/twin/summary")).status()).isEqualTo(200);
        assertThat(forwarded).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private void start(VertxProperties.Security security) {
        VertxProperties properties = TestProperties.withSecurity(0, URI.create("http://127.0.0.1:1"), security);
        server = new VertxHttpServer(vertx, properties, new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                forwarded.add(request);
                return CompletableFuture.completedFuture(new FacadeResponse(200, List.of(), empty()));
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return CompletableFuture.completedFuture(new ProfileSummary("profile-1", "0", "0", "0", "0", "0"));
            }
        }, new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
        client = vertx.createHttpClient();
    }

    private RequestOptions request(HttpMethod method, String uri) {
        return new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(server.actualPort()).setURI(uri);
    }

    private RequestOptions gateway(HttpMethod method, String uri) {
        return request(method, uri).putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
    }

    private RequestOptions renderer(HttpMethod method, String uri) {
        return request(method, uri).putHeader("Authorization", "Bearer " + TestProperties.RENDERER_TOKEN);
    }

    private Result send(RequestOptions options) {
        return client.request(options)
                .compose(request -> request.send())
                .compose(response -> response.body().map(body -> new Result(
                        response.statusCode(), response.getHeader("cache-control"), body)))
                .toCompletionStage().toCompletableFuture().join();
    }

    private static org.naruprof.vertx.contract.transport.ResponseBody empty() {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean done;

            @Override
            public void request(long amount) {
                if (!done) {
                    done = true;
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
                done = true;
            }
        });
    }

    private record Result(int status, String cacheControl, Buffer body) {
        String error() {
            return new JsonObject(body).getString("error");
        }
    }
}
