package org.naruprof.vertx.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.ext.web.client.WebClient;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.ResponseBody;

class VertxHttpServerTest {
    private final Vertx vertx = Vertx.vertx();
    private VertxHttpServer server;
    private HttpClient client;
    private WebClient webClient;

    @AfterEach
    void stop() {
        if (client != null) {
            client.close().toCompletionStage().toCompletableFuture().join();
        }
        if (webClient != null) {
            webClient.close();
        }
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void servesTwinSummaryAsJson() {
        start(() -> CompletableFuture.completedFuture(new ProfileSummary(
                "profile-1", "3", "1", "1", "2", "1")));

        var response = get("/api/naruprof/twin/summary")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.getHeader("content-type")).startsWith("application/json");
        assertThat(response.body().toString())
                .isEqualTo("{\"profileId\":\"profile-1\",\"sequence\":\"3\",\"teachingSessions\":\"1\","
                        + "\"practiceSessions\":\"1\",\"propositions\":\"2\",\"reasoningChains\":\"1\"}");
    }

    @Test
    void passesTheTwinAnswerThroughWithItsOwnBytesAndContentType() {
        String twinBody = "{ \"profileId\": \"profile-1\", \"sequence\": \"3\", \"teachingSessions\": \"1\","
                + " \"practiceSessions\": \"1\", \"propositions\": \"2\", \"reasoningChains\": \"1\" }";
        start(() -> CompletableFuture.completedFuture(new ProfileSummary(
                "profile-1", "3", "1", "1", "2", "1", twinBody, "application/json; charset=utf-8")));

        var response = get("/api/naruprof/twin/summary")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.getHeader("content-type")).isEqualTo("application/json; charset=utf-8");
        assertThat(response.body().toString()).isEqualTo(twinBody);
    }

    @Test
    void mapsTwinUnavailableToContractResponse() {
        start(() -> CompletableFuture.failedFuture(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "twin unavailable")));

        var response = get("/api/naruprof/twin/summary")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body().toString())
                .isEqualTo("{\"code\":\"twin_unavailable\"}");
    }

    @Test
    void servesFocusedStreamingMilestoneDemo() {
        start(() -> CompletableFuture.completedFuture(new ProfileSummary(
                "profile-1", "3", "1", "1", "2", "1")));

        var response = get("/demo")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.getHeader("content-type"))
                .isEqualTo("text/html; charset=utf-8");
        assertThat(response.bodyAsString())
                .contains("Two-browser turn milestone")
                .contains("Browser A")
                .contains("Browser B")
                .contains("Static demo only")
                .contains("[DONE]");
    }

    @Test
    void forwardsPublicRequestToFacadeAndWritesItsResponse() {
        CompletableFuture<FacadeRequest> captured = new CompletableFuture<>();
        CompletableFuture<String> capturedBody = new CompletableFuture<>();
        PublicApplicationFacade facade = new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                StringBuilder body = new StringBuilder();
                request.body().subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ByteBuffer item) {
                        byte[] bytes = new byte[item.remaining()];
                        item.get(bytes);
                        body.append(new String(bytes));
                    }

                    @Override
                    public void onError(Throwable error) {
                        captured.completeExceptionally(error);
                    }

                    @Override
                    public void onComplete() {
                        capturedBody.complete(body.toString());
                        captured.complete(request);
                    }
                });
                return captured.thenApply(ignored -> new FacadeResponse(
                        202,
                        List.of(new Header("X-Forwarded", "yes")),
                        responseBody("accepted")));
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
        };
        start(facade);

        var response = post("/api/chat")
                .addQueryParam("mode", "teaching")
                .addQueryParam("mode", "stream")
                .putHeader("X-Test", "header")
                .sendBuffer(io.vertx.core.buffer.Buffer.buffer("input"))
                .toCompletionStage().toCompletableFuture().join();

        FacadeRequest request = captured.join();
        assertThat(capturedBody.join()).isEqualTo("input");
        assertThat(request.method()).isEqualTo(org.naruprof.vertx.contract.transport.HttpMethod.POST);
        assertThat(request.path()).isEqualTo("/api/chat");
        assertThat(request.query()).extracting(value -> value.value())
                .containsExactly("teaching", "stream");
        assertThat(request.headers()).anyMatch(value ->
                value.name().equalsIgnoreCase("X-Test") && value.value().equals("header"));
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.getHeader("X-Forwarded")).isEqualTo("yes");
        assertThat(response.body().toString()).isEqualTo("accepted");
    }

    @Test
    void forwardsChatAdmissionBodyAndPreservesSseResponse() {
        CompletableFuture<String> capturedBody = new CompletableFuture<>();
        CompletableFuture<Void> bodyRead = new CompletableFuture<>();
        start(new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                request.body().subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ByteBuffer item) {
                        byte[] bytes = new byte[item.remaining()];
                        item.get(bytes);
                        capturedBody.complete(new String(bytes));
                    }

                    @Override public void onError(Throwable error) {
                        capturedBody.completeExceptionally(error);
                    }

                    @Override public void onComplete() {
                        bodyRead.complete(null);
                    }
                });
                // Like LearnHarness handlers (and their NARU ports): answer after reading the body.
                // A peer that answers first gets the rest of the body abandoned.
                return bodyRead.thenApply(ignored -> new FacadeResponse(
                        200,
                        List.of(
                                new Header("Content-Type", "text/event-stream"),
                                new Header("Cache-Control", "no-cache, no-transform"),
                                new Header("X-Accel-Buffering", "no")),
                        responseBody("data: {\"type\":\"agent_start\"}\n\n")));
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
        });

        var response = post("/api/chat")
                .sendJsonObject(new io.vertx.core.json.JsonObject()
                        .put("chatId", "chat_1")
                        .put("input", new io.vertx.core.json.JsonObject()
                                .put("type", "text")
                                .put("text", "Why is 1/2 equal to 2/4?")))
                .toCompletionStage().toCompletableFuture().join();

        assertThat(capturedBody.join()).isEqualTo(
                "{\"chatId\":\"chat_1\",\"input\":{\"type\":\"text\",\"text\":\"Why is 1/2 equal to 2/4?\"}}");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.getHeader("content-type")).isEqualTo("text/event-stream");
        assertThat(response.getHeader("cache-control")).isEqualTo("no-cache, no-transform");
        assertThat(response.body().toString()).isEqualTo("data: {\"type\":\"agent_start\"}\n\n");
    }

    @Test
    void forwardsChatStreamReattachmentToNaruWithoutOwningTurnState() {
        CompletableFuture<FacadeRequest> forwarded = new CompletableFuture<>();
        start(new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                forwarded.complete(request);
                return CompletableFuture.completedFuture(new FacadeResponse(
                        200,
                        List.of(
                                new Header("Content-Type", "text/event-stream"),
                                new Header("Cache-Control", "no-cache, no-transform"),
                                new Header("X-Accel-Buffering", "no")),
                        responseBody("data: {\"type\":\"turn-settled\"}\n\ndata: [DONE]\n\n")));
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
        });

        var response = get("/api/chats/chat_1/stream")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(forwarded.join().method()).isEqualTo(
                org.naruprof.vertx.contract.transport.HttpMethod.GET);
        assertThat(forwarded.join().path()).isEqualTo("/api/chats/chat_1/stream");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.getHeader("content-type")).isEqualTo("text/event-stream");
        assertThat(response.body().toString())
                .isEqualTo("data: {\"type\":\"turn-settled\"}\n\ndata: [DONE]\n\n");
    }

    @Test
    void forwardsJobsRequestsUnvalidatedBecauseNaruOwnsTheirOutcome() {
        CompletableFuture<FacadeRequest> forwarded = new CompletableFuture<>();
        start(forwardingFacade(forwarded));

        var invalid = get("/api/jobs")
                .addQueryParam("chatId", "bad/id")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(invalid.statusCode()).isEqualTo(202);
        assertThat(forwarded.join().query())
                .extracting(value -> value.value())
                .containsExactly("bad/id");
    }

    @Test
    void forwardsJobsMethodRefusalToNaru() {
        CompletableFuture<FacadeRequest> forwarded = new CompletableFuture<>();
        start(forwardingFacade(forwarded));

        post("/api/jobs").send().toCompletionStage().toCompletableFuture().join();

        assertThat(forwarded.join().method())
                .isEqualTo(org.naruprof.vertx.contract.transport.HttpMethod.POST);
    }

    @Test
    void demoIsNotServedUnlessEnabled() {
        server = new VertxHttpServer(vertx, TestProperties.of(18082,
                URI.create("http://127.0.0.1:8082"), URI.create("http://127.0.0.1:8083"), "profile-1"),
                forwardingFacade(new CompletableFuture<>()), new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();

        var response = webClient().get(18082, "127.0.0.1", "/demo")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(404);
    }

    private void start(TwinSummaryProvider provider) {
        PublicApplicationFacade facade = new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return provider.get();
            }
        };
        server = new VertxHttpServer(vertx, demoProperties(), facade, new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
        awaitRunning();
    }

    private void start(PublicApplicationFacade facade) {
        server = new VertxHttpServer(vertx, demoProperties(), facade, new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
        awaitRunning();
    }

    private static VertxProperties demoProperties() {
        VertxProperties base = TestProperties.of(18082,
                URI.create("http://127.0.0.1:8082"), URI.create("http://127.0.0.1:8083"), "profile-1");
        return new VertxProperties(base.port(), base.host(), base.naruHttpUrl(), base.twinUrl(),
                base.profileId(), base.security(), base.peers(), true);
    }

    private io.vertx.ext.web.client.HttpRequest<io.vertx.core.buffer.Buffer> get(String path) {
        return webClient().get(18082, "127.0.0.1", path)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
    }

    private io.vertx.ext.web.client.HttpRequest<io.vertx.core.buffer.Buffer> post(String path) {
        return webClient().post(18082, "127.0.0.1", path)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
    }

    private static PublicApplicationFacade forwardingFacade(CompletableFuture<FacadeRequest> forwarded) {
        return new PublicApplicationFacade() {
            @Override
            public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
                forwarded.complete(request);
                return CompletableFuture.completedFuture(new FacadeResponse(
                        202, List.of(), responseBody("jobs")));
            }

            @Override
            public CompletionStage<ProfileSummary> twinSummary() {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }
        };
    }

    private static ResponseBody responseBody(String value) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;

            @Override
            public void request(long amount) {
                if (!sent && amount > 0) {
                    sent = true;
                    subscriber.onNext(ByteBuffer.wrap(value.getBytes()));
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
                sent = true;
            }
        });
    }

    private HttpClient request() {
        if (client == null) {
            client = vertx.createHttpClient();
        }
        return client;
    }

    private WebClient webClient() {
        if (webClient == null) {
            webClient = WebClient.create(vertx);
        }
        return webClient;
    }

    private void awaitRunning() {
        for (int attempt = 0; attempt < 50 && !server.isRunning(); attempt++) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
        assertThat(server.isRunning()).isTrue();
    }

    @FunctionalInterface
    private interface TwinSummaryProvider {
        CompletionStage<ProfileSummary> get();
    }
}
