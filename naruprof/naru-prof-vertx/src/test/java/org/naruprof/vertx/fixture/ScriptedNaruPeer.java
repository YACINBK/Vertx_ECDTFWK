package org.naruprof.vertx.fixture;

import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic stand-in for the NARU Servlet facade, scripted from the test. It owns the turn
 * the way NARU does: {@code POST /api/chat} admits (409 on overlap), {@code GET
 * /api/chats/{id}/stream} replays the compact active turn then tails live frames, settlement
 * broadcasts {@code turn-settled} + {@code [DONE]} once, and only {@code POST
 * /api/activity/abort} stops the turn. A subscriber disconnect only detaches that view.
 */
public final class ScriptedNaruPeer implements AutoCloseable {
    public static final String CHAT_ID = "chat_1";

    private final Vertx vertx;
    private final HttpServer server;
    private final List<HttpServerResponse> turnSubscribers = new CopyOnWriteArrayList<>();
    private final List<HttpServerResponse> eventSubscribers = new CopyOnWriteArrayList<>();
    private final AtomicInteger aborts = new AtomicInteger();
    private final AtomicInteger hangingClosed = new AtomicInteger();
    private final AtomicReference<MultiMap> lastHeaders = new AtomicReference<>();
    private final AtomicReference<String> lastUri = new AtomicReference<>();
    private volatile boolean turnActive;
    private volatile String snapshot = "";

    public ScriptedNaruPeer(Vertx vertx) {
        this.vertx = vertx;
        this.server = vertx.createHttpServer().requestHandler(this::handle);
        server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().join();
    }

    /** Import limit as in the source (lib/notes-import-limits.ts MAX_IMPORT_BODY_BYTES). */
    public static final long IMPORT_LIMIT = 26L * 1024 * 1024;
    public static final String PEER_IMPORT_REFUSAL = "{\"error\":\"refused by the peer\"}";
    private static final java.util.Set<String> UPLOAD_ROUTES =
            java.util.Set.of("/api/graph/import", "/api/subscriptions", "/api/sink", "/api/early");
    private final java.util.concurrent.atomic.AtomicLong uploadReceived = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicInteger uploadsClosedEarly = new AtomicInteger();

    /**
     * Streaming upload routes. {@code /api/graph/import} refuses like the source (advertised or
     * streamed bytes above the limit → 413, before reading the rest); {@code /api/subscriptions}
     * is a silent sink that never answers; {@code /api/sink} counts everything and answers at end.
     */
    private void upload(HttpServerRequest request, String path) {
        uploadReceived.set(0);
        HttpServerResponse response = request.response();
        if (path.equals("/api/early")) {
            // Like the source's busy/precheck refusals: answer before reading, then drain the
            // declared body on the same keep-alive connection (as Node does).
            json(response, 409, "{\"error\":\"answered before reading\"}");
            request.handler(chunk -> uploadReceived.addAndGet(chunk.length()));
            return;
        }
        response.closeHandler(ignored -> {
            if (!response.ended()) {
                uploadsClosedEarly.incrementAndGet();
            }
        });
        boolean faithful = path.equals("/api/graph/import");
        String declared = request.getHeader("content-length");
        if (faithful && declared != null && Long.parseLong(declared) > IMPORT_LIMIT) {
            json(response, 413, PEER_IMPORT_REFUSAL);
            return;
        }
        request.handler(chunk -> {
            long total = uploadReceived.addAndGet(chunk.length());
            if (faithful && total > IMPORT_LIMIT && !response.ended()) {
                request.pause();
                json(response, 413, PEER_IMPORT_REFUSAL);
            }
        });
        request.endHandler(ignored -> {
            if (!path.equals("/api/subscriptions") && !response.ended()) {
                json(response, 200, new JsonObject().put("bytes", uploadReceived.get()).encode());
            }
        });
    }

    public long uploadReceived() {
        return uploadReceived.get();
    }

    public int uploadsClosedEarly() {
        return uploadsClosedEarly.get();
    }

    public int port() {
        return server.actualPort();
    }

    private void handle(HttpServerRequest request) {
        lastHeaders.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
        lastUri.set(request.uri());
        String path = request.path();
        if (request.method().name().equals("POST") && UPLOAD_ROUTES.contains(path)) {
            upload(request, path);
            return;
        }
        request.body().onSuccess(body -> route(request, path, body));
    }

    private void route(HttpServerRequest request, String path, Buffer body) {
        HttpServerResponse response = request.response();
        switch (request.method().name() + " " + path) {
            case "POST /api/chats" -> json(response, 200, new JsonObject()
                    .put("id", CHAT_ID).put("title", new JsonObject(body).getString("title")).encode());
            case "POST /api/chat" -> {
                if (turnActive) {
                    json(response, 409, "{\"error\":\"A turn is already running for this chat.\"}");
                } else {
                    turnActive = true;
                    snapshot = "";
                    json(response, 200, "{\"ok\":true}");
                }
            }
            case "GET /api/chats/" + CHAT_ID + "/stream" -> attach(response);
            case "POST /api/activity/abort" -> {
                aborts.incrementAndGet();
                json(response, 200, "{\"ok\":true}");
            }
            case "GET /api/events" -> {
                sse(response).write(": connected\n\n");
                eventSubscribers.add(response);
                response.closeHandler(ignored -> eventSubscribers.remove(response));
            }
            case "GET /api/echo" -> json(response, 200, new JsonObject()
                    .put("uri", request.uri())
                    .put("body", body.toString(StandardCharsets.UTF_8))
                    .encode());
            case "GET /api/split" -> {
                // "[DONE]" and a UTF-8 multi-byte character (é = C3 A9) split across writes.
                HttpServerResponse sse = sse(response);
                sse.write(Buffer.buffer("data: {\"text\":\"caf"))
                        .compose(ignored -> later(Buffer.buffer(new byte[] {(byte) 0xC3})))
                        .compose(chunk -> sse.write(chunk))
                        .compose(ignored -> later(Buffer.buffer(new byte[] {(byte) 0xA9})))
                        .compose(chunk -> sse.write(chunk))
                        .compose(ignored -> sse.write("\"}\n\n: keepalive\n\nevent: x\ndata: [DO"))
                        .compose(ignored -> later(Buffer.buffer("NE]\n\n")))
                        .onSuccess(sse::end);
            }
            case "GET /api/fail-after-headers" -> sse(response).write("data: {\"type\":\"partial\"}\n\n")
                    .onSuccess(ignored -> vertx.setTimer(50, id -> request.connection().close()));
            case "GET /api/hang" -> response.closeHandler(ignored -> hangingClosed.incrementAndGet());
            // Phase 4: a long route (no header deadline) that never answers.
            case "POST /api/plugins/slow/call" -> response.closeHandler(ignored -> hangingClosed.incrementAndGet());
            case "GET /api/slow" -> vertx.setTimer(Long.parseLong(request.getParam("ms", "500")),
                    timer -> json(response, 200, "{\"slow\":true}"));
            case "GET /api/answer-503" -> json(response, 503,
                    "{\"error\":\"No model configured\",\"code\":\"models_not_configured\"}");
            case "GET /api/flood" -> flood(response, Long.parseLong(request.getParam("bytes", "67108864")));
            case "GET /api/drip" -> drip(response, Integer.parseInt(request.getParam("frames", "20")),
                    Long.parseLong(request.getParam("everyMs", "50")));
            case "GET /api/error-then-settle" -> sse(response).end(
                    "data: {\"type\":\"message_update\",\"text\":\"partial\"}\n\n"
                            + "data: {\"type\":\"error\",\"error\":\"provider failed\"}\n\n"
                            + "data: {\"type\":\"turn-settled\",\"saveFailed\":true}\n\n"
                            + "data: [DONE]\n\n");
            case "GET /api/no-content" -> response.setStatusCode(204).end();
            case "GET /api/binary" -> response.putHeader("content-type", "image/png")
                    .end(Buffer.buffer(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, (byte) 0xFF}));
            default -> json(response, 404, "{\"error\":\"Not found\"}");
        }
    }

    private io.vertx.core.Future<Buffer> later(Buffer value) {
        io.vertx.core.Promise<Buffer> promise = io.vertx.core.Promise.promise();
        vertx.setTimer(20, ignored -> promise.complete(value));
        return promise.future();
    }

    // attach/emitPartial/settle are serialised: attach runs on a connection's event loop while
    // tests drive the turn from their own thread (a fixture race, not a facade concern).
    private synchronized void attach(HttpServerResponse response) {
        sse(response);
        if (!turnActive) {
            // Idle reattachment: settled sentinel only.
            response.end("data: {\"type\":\"turn-settled\"}\n\ndata: [DONE]\n\n");
            return;
        }
        response.write(frame(new JsonObject().put("type", "message_update").put("text", snapshot)));
        turnSubscribers.add(response);
        response.closeHandler(ignored -> turnSubscribers.remove(response));
    }

    /** Advances the live turn; every attached view receives the replacement slot. */
    public synchronized void emitPartial(String text) {
        snapshot = text;
        String frame = frame(new JsonObject().put("type", "message_update").put("text", text));
        turnSubscribers.forEach(subscriber -> subscriber.write(frame));
    }

    /** Settles the turn exactly once and closes every attached view. */
    public synchronized void settle(String answer) {
        turnActive = false;
        snapshot = answer;
        String frames = frame(new JsonObject().put("type", "turn-settled").put("answer", answer))
                + "data: [DONE]\n\n";
        List<HttpServerResponse> attached = List.copyOf(turnSubscribers);
        turnSubscribers.clear();
        attached.forEach(subscriber -> subscriber.end(frames));
    }

    public int turnSubscribers() {
        return turnSubscribers.size();
    }

    public int eventSubscribers() {
        return eventSubscribers.size();
    }

    public int aborts() {
        return aborts.get();
    }

    // ── Phase 3 streaming fixtures ───────────────────────────────────────────────────────────

    private final java.util.concurrent.atomic.AtomicLong floodWritten = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicInteger floodsClosedEarly = new AtomicInteger();
    private final List<Long> dripWrittenAt = new CopyOnWriteArrayList<>();

    /** Writes {@code total} bytes as fast as the connection ACCEPTS them (honours writeQueueFull). */
    private void flood(HttpServerResponse response, long total) {
        floodWritten.set(0);
        response.setChunked(true).putHeader("content-type", "application/octet-stream");
        response.closeHandler(ignored -> {
            if (!response.ended()) {
                floodsClosedEarly.incrementAndGet();
            }
        });
        Buffer chunk = Buffer.buffer(new byte[64 * 1024]);
        Runnable[] pump = new Runnable[1];
        pump[0] = () -> {
            while (!response.closed() && !response.writeQueueFull() && floodWritten.get() < total) {
                response.write(chunk);
                floodWritten.addAndGet(chunk.length());
            }
            if (response.closed()) {
                return;
            }
            if (floodWritten.get() >= total) {
                response.end();
            } else {
                response.drainHandler(ignored -> pump[0].run());
            }
        };
        pump[0].run();
    }

    /** One SSE frame every {@code everyMs}; records when each frame was handed to the socket. */
    private void drip(HttpServerResponse response, int frames, long everyMs) {
        dripWrittenAt.clear();
        sse(response);
        int[] sent = {0};
        vertx.setPeriodic(everyMs, timer -> {
            if (response.closed()) {
                vertx.cancelTimer(timer);
                return;
            }
            dripWrittenAt.add(System.nanoTime());
            response.write("data: {\"seq\":" + sent[0] + "}\n\n");
            if (++sent[0] == frames) {
                vertx.cancelTimer(timer);
                response.end("data: [DONE]\n\n");
            }
        });
    }

    public long floodWritten() {
        return floodWritten.get();
    }

    public int floodsClosedEarly() {
        return floodsClosedEarly.get();
    }

    public List<Long> dripWrittenAt() {
        return List.copyOf(dripWrittenAt);
    }

    public int hangingClosed() {
        return hangingClosed.get();
    }

    public boolean turnActive() {
        return turnActive;
    }

    public MultiMap lastHeaders() {
        return lastHeaders.get();
    }

    public String lastUri() {
        return lastUri.get();
    }

    private static String frame(JsonObject value) {
        return "data: " + value.encode() + "\n\n";
    }

    private static HttpServerResponse sse(HttpServerResponse response) {
        return response.setChunked(true)
                .putHeader("content-type", "text/event-stream")
                .putHeader("cache-control", "no-cache, no-transform")
                .putHeader("x-accel-buffering", "no");
    }

    private static void json(HttpServerResponse response, int status, String body) {
        response.setStatusCode(status).putHeader("content-type", "application/json").end(body);
    }

    @Override
    public void close() {
        server.close().toCompletionStage().toCompletableFuture().join();
    }
}
