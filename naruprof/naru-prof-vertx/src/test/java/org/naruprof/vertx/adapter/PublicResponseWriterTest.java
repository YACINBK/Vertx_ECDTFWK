package org.naruprof.vertx.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.ResponseBody;

class PublicResponseWriterTest {
    private Vertx vertx;
    private HttpServer server;
    private WebClient client;

    @BeforeEach
    void startServer() {
        vertx = Vertx.vertx();
        PublicResponseWriter writer = new PublicResponseWriter();
        Router router = Router.router(vertx);
        router.get("/stream").handler(context -> writer.write(
                context.response(),
                new FacadeResponse(
                        201,
                        List.of(new Header("X-Test", "writer")),
                        body("first", "second"))));
        server = vertx.createHttpServer().requestHandler(router);
        server.listen(18083).toCompletionStage().toCompletableFuture().join();
        client = WebClient.create(vertx);
    }

    @AfterEach
    void stopServer() {
        client.close();
        server.close().toCompletionStage().toCompletableFuture().join();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void writesStatusHeadersAndAllStreamedChunks() {
        var response = client.get(18083, "127.0.0.1", "/stream")
                .send().toCompletionStage().toCompletableFuture().join();

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.getHeader("X-Test")).isEqualTo("writer");
        assertThat(response.body().toString()).isEqualTo("firstsecond");
    }

    private static ResponseBody body(String... chunks) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private int index;
            private boolean cancelled;

            @Override
            public void request(long amount) {
                if (cancelled) {
                    return;
                }
                for (long sent = 0; sent < amount && index < chunks.length; sent++) {
                    subscriber.onNext(ByteBuffer.wrap(chunks[index++].getBytes()));
                }
                if (index == chunks.length) {
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        });
    }
}
