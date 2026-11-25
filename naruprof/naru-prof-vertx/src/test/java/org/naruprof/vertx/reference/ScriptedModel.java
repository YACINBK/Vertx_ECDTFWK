package org.naruprof.vertx.reference;

import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic OpenAI-compatible model endpoint for the reference peer's custom provider
 * ({@code GET /v1/models}, streaming {@code POST /v1/chat/completions}).
 *
 * <p>A scripted turn streams its {@code before} words, then holds at a gate until the test calls
 * {@link Turn#release()}, then streams {@code after} words and stops. That makes "partial before
 * settlement", overlap (409) and mid-turn detach deterministic. Requests with no scripted turn
 * queued (titles, follow-up helper calls) get an immediate one-word answer.
 */
public final class ScriptedModel implements AutoCloseable {
    public static final String MODEL_ID = "fixture-model";

    private final HttpServer server;
    private final ConcurrentLinkedQueue<Turn> scripted = new ConcurrentLinkedQueue<>();
    private final java.util.List<Turn> all = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicInteger completions = new AtomicInteger();
    private final AtomicInteger abandoned = new AtomicInteger();

    public ScriptedModel(Vertx vertx) {
        server = vertx.createHttpServer().requestHandler(this::handle);
        server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().join();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.actualPort() + "/v1";
    }

    /** Queues the next streamed turn. */
    public Turn script(List<String> before, List<String> after) {
        return scriptFor(null, before, after);
    }

    /**
     * Queues a turn served only to a request whose body contains {@code marker} (e.g. the
     * learner's question). Background calls the baseline makes on its own (titles, extraction)
     * then cannot consume it.
     */
    public Turn scriptFor(String marker, List<String> before, List<String> after) {
        Turn turn = new Turn(marker, before, after);
        scripted.add(turn);
        all.add(turn);
        return turn;
    }

    private Turn take(String requestBody) {
        for (Turn turn : scripted) {
            if ((turn.marker == null || requestBody.contains(turn.marker)) && scripted.remove(turn)) {
                return turn;
            }
        }
        return null;
    }

    public int completions() {
        return completions.get();
    }

    /** Completion streams the caller closed before they finished (e.g. an abort). */
    public int abandoned() {
        return abandoned.get();
    }

    private void handle(HttpServerRequest request) {
        if (request.method().name().equals("GET") && request.path().equals("/v1/models")) {
            request.response().putHeader("content-type", "application/json").end(new JsonObject()
                    .put("object", "list")
                    .put("data", new JsonArray().add(new JsonObject()
                            .put("id", MODEL_ID).put("object", "model").put("owned_by", "fixture")))
                    .encode());
            return;
        }
        if (request.method().name().equals("POST") && request.path().equals("/v1/chat/completions")) {
            request.body().onSuccess(body -> complete(request.response(), new JsonObject(body), body.toString()));
            return;
        }
        request.response().setStatusCode(404).end();
    }

    private void complete(HttpServerResponse response, JsonObject request, String raw) {
        completions.incrementAndGet();
        Turn turn = take(raw);
        List<String> before = turn == null ? List.of("ok") : turn.before;
        List<String> after = turn == null ? List.of() : turn.after;
        if (!request.getBoolean("stream", false)) {
            response.putHeader("content-type", "application/json").end(new JsonObject()
                    .put("id", "fixture").put("object", "chat.completion").put("created", 0).put("model", MODEL_ID)
                    .put("choices", new JsonArray().add(new JsonObject().put("index", 0)
                            .put("message", new JsonObject().put("role", "assistant")
                                    .put("content", String.join("", before) + String.join("", after)))
                            .put("finish_reason", "stop")))
                    .put("usage", usage())
                    .encode());
            return;
        }
        response.setChunked(true).putHeader("content-type", "text/event-stream");
        response.closeHandler(ignored -> {
            if (!response.ended()) {
                abandoned.incrementAndGet();
            }
        });
        boolean[] first = {true};
        before.forEach(word -> response.write(chunk(word, first)));
        Promise<Void> gate = turn == null ? null : turn.gate;
        (gate == null ? io.vertx.core.Future.<Void>succeededFuture() : gate.future()).onComplete(ignored -> {
            if (response.closed()) {
                return;
            }
            after.forEach(word -> response.write(chunk(word, first)));
            response.write("data: " + new JsonObject()
                    .put("id", "fixture").put("object", "chat.completion.chunk").put("created", 0).put("model", MODEL_ID)
                    .put("choices", new JsonArray().add(new JsonObject().put("index", 0)
                            .put("delta", new JsonObject()).put("finish_reason", "stop")))
                    .put("usage", usage()).encode() + "\n\n");
            response.end("data: [DONE]\n\n");
        });
    }

    private static String chunk(String word, boolean[] first) {
        JsonObject delta = new JsonObject().put("content", word);
        if (first[0]) {
            delta.put("role", "assistant");
            first[0] = false;
        }
        return "data: " + new JsonObject()
                .put("id", "fixture").put("object", "chat.completion.chunk").put("created", 0).put("model", MODEL_ID)
                .put("choices", new JsonArray().add(new JsonObject()
                        .put("index", 0).put("delta", delta).putNull("finish_reason")))
                .encode() + "\n\n";
    }

    private static JsonObject usage() {
        return new JsonObject().put("prompt_tokens", 10).put("completion_tokens", 5).put("total_tokens", 15);
    }

    @Override
    public void close() {
        all.forEach(Turn::release);
        server.close().toCompletionStage().toCompletableFuture().join();
    }

    /** One gated turn. */
    public static final class Turn {
        private final String marker;
        private final List<String> before;
        private final List<String> after;
        private final Promise<Void> gate = Promise.promise();

        private Turn(String marker, List<String> before, List<String> after) {
            this.marker = marker;
            this.before = List.copyOf(before);
            this.after = List.copyOf(after);
        }

        public void release() {
            gate.tryComplete();
        }
    }
}
