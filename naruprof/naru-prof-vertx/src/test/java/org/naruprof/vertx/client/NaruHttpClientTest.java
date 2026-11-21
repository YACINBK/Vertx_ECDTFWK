package org.naruprof.vertx.client;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.HttpMethod;
import org.naruprof.vertx.contract.transport.RequestBody;

class NaruHttpClientTest {
    private Vertx vertx;
    private io.vertx.core.http.HttpClient client;
    private HttpServer server;
    private HttpServer publicServer;
    private WebClient publicClient;
    private CompletableFuture<String> peerBody;
    private CompletableFuture<HttpServerResponse> streamResponse;
    private CompletableFuture<HttpServerResponse> publicStreamResponse;
    private CompletableFuture<HttpServerResponse> reattachedResponse;

    @BeforeEach
    void startPeer() {
        vertx = Vertx.vertx();
        streamResponse = new CompletableFuture<>();
        publicStreamResponse = new CompletableFuture<>();
        reattachedResponse = new CompletableFuture<>();
        peerBody = new CompletableFuture<>();
        server = vertx.createHttpServer().requestHandler(request ->
                request.body().onSuccess(body -> {
                    peerBody.complete(body.toString());
                    if (request.path().equals("/api/stream")
                            || request.path().equals("/api/chat")
                            || request.path().equals("/api/chats/chat_1/stream")) {
                        HttpServerResponse response = request.response()
                                .putHeader("Content-Type", "text/event-stream")
                                .setChunked(true);
                        if (request.path().equals("/api/chats/chat_1/stream")) {
                            response.end("partialsettled");
                            reattachedResponse.complete(response);
                            return;
                        }
                        response.write("partial").onComplete(result -> {
                            streamResponse.complete(response);
                            publicStreamResponse.complete(response);
                        });
                    } else {
                        request.response()
                                .putHeader("X-Peer", "fixture")
                                .end(body.toString() + "|" + request.query() + "|"
                                        + request.getHeader("X-Test"));
                    }
                }));
        server.listen(0).toCompletionStage().toCompletableFuture().join();
    }

    @AfterEach
    void stopPeer() {
        server.close().toCompletionStage().toCompletableFuture().join();
        if (publicClient != null) {
            publicClient.close();
        }
        if (publicServer != null) {
            publicServer.close().toCompletionStage().toCompletableFuture().join();
        }
        client.close().toCompletionStage().toCompletableFuture().join();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void forwardsFinitePublicRequestBodyThroughNaruTransport() throws Exception {
        client = vertx.createHttpClient();
        NaruHttpClient naruClient = new NaruHttpClient(client,
                new VertxProperties(8081, "127.0.0.1",
                        URI.create("http://127.0.0.1:" + server.actualPort()),
                        URI.create("http://127.0.0.1:8083"), "development", "twin-token"));
        Router router = Router.router(vertx);
        router.route("/api/*").handler(context ->
                naruClient.exchange(new PublicRequestTranslator().translate(context))
                        .whenComplete((response, error) -> {
                            if (error != null) {
                                context.fail(error);
                            } else {
                                new PublicResponseWriter().write(context.response(), response);
                            }
                        }));
        publicServer = vertx.createHttpServer().requestHandler(router)
                .listen(0).toCompletionStage().toCompletableFuture().join();
        publicClient = WebClient.create(vertx);

        var responseFuture = publicClient.post(publicServer.actualPort(), "127.0.0.1", "/api/fixture")
                .sendBuffer(Buffer.buffer("public-body"))
                .toCompletionStage().toCompletableFuture();

        assertThat(peerBody.get(1, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("public-body");
        var response = responseFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.bodyAsString()).isEqualTo("public-body|null|null");
    }

    @Test
    void forwardsPartialSseBeforeNaruPeerSettlesThroughPublicHttp() throws Exception {
        client = vertx.createHttpClient();
        NaruHttpClient naruClient = new NaruHttpClient(client,
                new VertxProperties(8081, "127.0.0.1",
                        URI.create("http://127.0.0.1:" + server.actualPort()),
                        URI.create("http://127.0.0.1:8083"), "development", "twin-token"));
        Router router = Router.router(vertx);
        router.route("/api/*").handler(context ->
                naruClient.exchange(new PublicRequestTranslator().translate(context))
                        .whenComplete((response, error) -> {
                            if (error != null) {
                                context.fail(error);
                            } else {
                                new PublicResponseWriter().write(context.response(), response);
                            }
                        }));
        publicServer = vertx.createHttpServer().requestHandler(router)
                .listen(0).toCompletionStage().toCompletableFuture().join();
        publicClient = WebClient.create(vertx);

        CompletableFuture<String> firstChunk = new CompletableFuture<>();
        CompletableFuture<Void> publicEnd = new CompletableFuture<>();
        client.request(io.vertx.core.http.HttpMethod.POST, publicServer.actualPort(),
                        "127.0.0.1", "/api/chat")
                .onSuccess(request -> {
                    request.response(result -> {
                        if (result.failed()) {
                            firstChunk.completeExceptionally(result.cause());
                            return;
                        }
                        result.result().handler(buffer -> firstChunk.complete(buffer.toString()));
                        result.result().endHandler(ignored -> publicEnd.complete(null));
                    });
                    request.end("{}");
                })
                .onFailure(firstChunk::completeExceptionally);

        assertThat(firstChunk.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .isEqualTo("partial");
        assertThat(publicEnd).isNotCompleted();
        publicStreamResponse.get(1, java.util.concurrent.TimeUnit.SECONDS).end("settled");
        publicEnd.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void disconnectsFirstPublicViewAndReattachesSecondViewToSameNaruTurn() throws Exception {
        client = vertx.createHttpClient();
        NaruHttpClient naruClient = new NaruHttpClient(client,
                new VertxProperties(8081, "127.0.0.1",
                        URI.create("http://127.0.0.1:" + server.actualPort()),
                        URI.create("http://127.0.0.1:8083"), "development", "twin-token"));
        Router router = Router.router(vertx);
        router.route("/api/*").handler(context ->
                naruClient.exchange(new PublicRequestTranslator().translate(context))
                        .whenComplete((response, error) -> {
                            if (error != null) {
                                context.fail(error);
                            } else {
                                new PublicResponseWriter().write(context.response(), response);
                            }
                        }));
        publicServer = vertx.createHttpServer().requestHandler(router)
                .listen(0).toCompletionStage().toCompletableFuture().join();

        CompletableFuture<io.vertx.core.http.HttpClientResponse> firstResponse = new CompletableFuture<>();
        CompletableFuture<String> firstChunk = new CompletableFuture<>();
        client.request(io.vertx.core.http.HttpMethod.POST, publicServer.actualPort(),
                        "127.0.0.1", "/api/chat")
                .onSuccess(request -> {
                    request.response(result -> {
                        if (result.failed()) {
                            firstResponse.completeExceptionally(result.cause());
                            return;
                        }
                        io.vertx.core.http.HttpClientResponse response = result.result();
                        firstResponse.complete(response);
                        response.handler(buffer -> firstChunk.complete(buffer.toString()));
                    });
                    request.end("{}");
                })
                .onFailure(firstResponse::completeExceptionally);

        io.vertx.core.http.HttpClientResponse first = firstResponse.get(5,
                java.util.concurrent.TimeUnit.SECONDS);
        assertThat(firstChunk.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .isEqualTo("partial");
        first.request().reset();
        first.request().connection().close().toCompletionStage().toCompletableFuture()
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        CompletableFuture<String> secondBody = new CompletableFuture<>();
        client.request(io.vertx.core.http.HttpMethod.GET, publicServer.actualPort(),
                        "127.0.0.1", "/api/chats/chat_1/stream")
                .onSuccess(request -> {
                    request.response(result -> {
                        if (result.failed()) {
                            secondBody.completeExceptionally(result.cause());
                            return;
                        }
                        result.result().body()
                                .onSuccess(body -> secondBody.complete(body.toString()));
                    });
                    request.end();
                })
                .onFailure(secondBody::completeExceptionally);

        assertThat(secondBody.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .isEqualTo("partialsettled");
        reattachedResponse.get(1, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void forwardsStreamingRequestMetadataAndExposesStreamingResponse() throws Exception {
        client = vertx.createHttpClient();
        NaruHttpClient naruClient = new NaruHttpClient(client,
                new VertxProperties(8081, "127.0.0.1",
                        URI.create("http://127.0.0.1:" + server.actualPort()),
                        URI.create("http://127.0.0.1:8083"), "development", "twin-token"));

        FacadeResponse response = naruClient.exchange(new FacadeRequest(
                HttpMethod.POST,
                "/api/fixture",
                List.of(new org.naruprof.vertx.contract.transport.QueryParameter("q", "one"),
                        new org.naruprof.vertx.contract.transport.QueryParameter("q", "two")),
                List.of(new Header("X-Test", "header")),
                body("first", "second"))).toCompletableFuture().get();

        StringBuilder received = new StringBuilder();
        response.body().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(1); }
            @Override public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                received.append(new String(bytes));
            }
            @Override public void onError(Throwable throwable) { throw new AssertionError(throwable); }
            @Override public void onComplete() { }
        });

        await().untilAsserted(() -> assertThat(received.toString())
                .isEqualTo("firstsecond|q=one&q=two|header"));
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers()).contains(new Header("X-Peer", "fixture"));
    }

    @Test
    void deliversPartialResponseWhenSubscriberRequestsIt() throws Exception {
        client = vertx.createHttpClient();
        NaruHttpClient naruClient = new NaruHttpClient(client,
                new VertxProperties(8081, "127.0.0.1",
                        URI.create("http://127.0.0.1:" + server.actualPort()),
                        URI.create("http://127.0.0.1:8083"), "development", "twin-token"));

        FacadeResponse response = naruClient.exchange(new FacadeRequest(
                HttpMethod.GET, "/api/stream", List.of(), List.of(), body()))
                .toCompletableFuture().get();
        StringBuilder received = new StringBuilder();
        CompletableFuture<Void> partial = new CompletableFuture<>();
        CompletableFuture<Void> complete = new CompletableFuture<>();
        CompletableFuture<Flow.Subscription> subscriptionReady = new CompletableFuture<>();

        response.body().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscriptionReady.complete(subscription);
                subscription.request(1);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                received.append(new String(bytes));
                if (received.toString().equals("partial")) {
                    partial.complete(null);
                }
            }

            @Override
            public void onError(Throwable error) {
                complete.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                complete.complete(null);
            }
        });

        partial.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        assertThat(received.toString()).isEqualTo("partial");
        streamResponse.join().end("settled");
        subscriptionReady.join().request(1);
        complete.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        assertThat(received.toString()).isEqualTo("partialsettled");
    }

    private static RequestBody body(String... values) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private int index;
            @Override public void request(long amount) {
                if (index < values.length) subscriber.onNext(ByteBuffer.wrap(values[index++].getBytes()));
                if (index == values.length) subscriber.onComplete();
            }
            @Override public void cancel() { }
        });
    }

    private static Await await() {
        return new Await();
    }

    private static final class Await {
        void untilAsserted(Runnable assertion) throws Exception {
            for (int attempt = 0; attempt < 50; attempt++) {
                try {
                    assertion.run();
                    return;
                } catch (AssertionError error) {
                    Thread.sleep(10);
                }
            }
            assertion.run();
        }
    }
}
