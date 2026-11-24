package org.naruprof.vertx.reference;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * One way of reaching LearnHarness semantics: the baseline called directly, or the same baseline
 * behind the Vert.x facade. Tests run identical calls against both and compare the answers.
 */
public final class HttpTarget {
    private final String name;
    private final HttpClient client;
    private final int port;
    private final Map<String, String> headers;

    public HttpTarget(String name, HttpClient client, int port, Map<String, String> headers) {
        this.name = name;
        this.client = client;
        this.port = port;
        this.headers = Map.copyOf(headers);
    }

    public String name() {
        return name;
    }

    /** The origin a browser on this target would send (same-origin writes). */
    public String origin() {
        return "http://127.0.0.1:" + port;
    }

    public Reply call(HttpMethod method, String uri, String json, String... extraHeaders) {
        RequestOptions options = options(method, uri);
        if (json != null) {
            options.putHeader("content-type", "application/json");
        }
        for (int index = 0; index + 1 < extraHeaders.length; index += 2) {
            options.putHeader(extraHeaders[index], extraHeaders[index + 1]);
        }
        CompletableFuture<Reply> result = new CompletableFuture<>();
        client.request(options)
                .compose(request -> json == null ? request.send() : request.send(json))
                .compose(response -> response.body().map(body -> new Reply(
                        response.statusCode(), header(response, "content-type"), header(response, "etag"),
                        body.toString(StandardCharsets.UTF_8))))
                .onSuccess(result::complete)
                .onFailure(result::completeExceptionally);
        return result.orTimeout(30, TimeUnit.SECONDS).join();
    }

    /** Sends a raw body with an explicit content type (multipart uploads, padded JSON). */
    public Reply callBytes(HttpMethod method, String uri, String contentType, Buffer body, String... extraHeaders) {
        RequestOptions options = options(method, uri).putHeader("content-type", contentType);
        for (int index = 0; index + 1 < extraHeaders.length; index += 2) {
            options.putHeader(extraHeaders[index], extraHeaders[index + 1]);
        }
        CompletableFuture<Reply> result = new CompletableFuture<>();
        client.request(options)
                .compose(request -> request.send(body))
                .compose(response -> response.body().map(payload -> new Reply(
                        response.statusCode(), header(response, "content-type"), header(response, "etag"),
                        payload.toString(StandardCharsets.UTF_8))))
                .onSuccess(result::complete)
                .onFailure(result::completeExceptionally);
        return result.orTimeout(60, TimeUnit.SECONDS).join();
    }

    /** Exact bytes and selected headers, for binary/asset comparisons (no text decoding). */
    public RawReply callRaw(HttpMethod method, String uri) {
        CompletableFuture<RawReply> result = new CompletableFuture<>();
        client.request(options(method, uri))
                .compose(request -> request.send())
                .compose(response -> response.body().map(payload -> {
                    Map<String, String> picked = new java.util.TreeMap<>();
                    for (String name : RAW_HEADERS) {
                        String value = response.getHeader(name);
                        if (value != null) {
                            picked.put(name, value);
                        }
                    }
                    return new RawReply(response.statusCode(), picked, payload.getBytes());
                }))
                .onSuccess(result::complete)
                .onFailure(result::completeExceptionally);
        return result.orTimeout(30, TimeUnit.SECONDS).join();
    }

    private static final List<String> RAW_HEADERS = List.of("content-type", "content-length", "cache-control",
            "content-disposition", "x-content-type-options", "transfer-encoding");

    public record RawReply(int status, Map<String, String> headers, byte[] body) {
        public String sha256() {
            try {
                return java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(body));
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    /** Opens a streamed GET (SSE) and returns a live view of it. */
    public Stream open(String uri) {
        return open(HttpMethod.GET, uri, null);
    }

    /** Opens a request whose response is streamed (SSE or NDJSON), e.g. a side-chat ask. */
    public Stream open(HttpMethod method, String uri, String json) {
        Stream stream = new Stream();
        RequestOptions options = options(method, uri);
        if (json != null) {
            options.putHeader("content-type", "application/json");
        }
        client.request(options)
                .onSuccess(request -> {
                    stream.request = request;
                    request.response().onSuccess(stream::attach).onFailure(error -> stream.failed = true);
                    if (json == null) {
                        request.end();
                    } else {
                        request.end(json);
                    }
                })
                .onFailure(error -> stream.failed = true);
        await(() -> stream.request != null || stream.failed, 10);
        return stream;
    }

    private RequestOptions options(HttpMethod method, String uri) {
        RequestOptions options = new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(port).setURI(uri);
        headers.forEach(options::putHeader);
        return options;
    }

    private static String header(HttpClientResponse response, String name) {
        return response.getHeader(name);
    }

    public static void await(BooleanSupplier condition, int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + seconds + "s");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
    }

    public record Reply(int status, String contentType, String etag, String body) {
    }

    /** A live SSE response. */
    public static final class Stream {
        private volatile HttpClientRequest request;
        private volatile HttpClientResponse response;
        private final Buffer received = Buffer.buffer();
        private volatile boolean ended;
        private volatile boolean failed;

        private void attach(HttpClientResponse value) {
            response = value;
            value.handler(chunk -> {
                synchronized (received) {
                    received.appendBuffer(chunk);
                }
            });
            value.endHandler(ignored -> ended = true);
            value.exceptionHandler(error -> failed = true);
        }

        public String text() {
            synchronized (received) {
                return received.toString(StandardCharsets.UTF_8);
            }
        }

        /** Complete SSE frames received so far (blank-line framed). */
        public List<String> frames() {
            String text = text();
            List<String> frames = new ArrayList<>();
            int start = 0;
            int end;
            while ((end = text.indexOf("\n\n", start)) >= 0) {
                frames.add(text.substring(start, end));
                start = end + 2;
            }
            return frames;
        }

        /** Complete NDJSON records received so far. */
        public List<String> lines() {
            String text = text();
            List<String> lines = new ArrayList<>();
            int start = 0;
            int end;
            while ((end = text.indexOf('\n', start)) >= 0) {
                if (end > start) {
                    lines.add(text.substring(start, end));
                }
                start = end + 1;
            }
            return lines;
        }

        public int status() {
            return response == null ? -1 : response.statusCode();
        }

        public String contentType() {
            return response == null ? null : response.getHeader("content-type");
        }

        public boolean ended() {
            return ended;
        }

        public boolean failed() {
            return failed;
        }

        public void disconnect() {
            request.connection().close();
        }
    }
}
