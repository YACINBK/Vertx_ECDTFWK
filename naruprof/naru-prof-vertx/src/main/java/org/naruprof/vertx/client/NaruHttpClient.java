package org.naruprof.vertx.client;

import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.streams.ReadStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.RequestBody;
import org.naruprof.vertx.contract.transport.ResponseBody;

/**
 * Private client for the NARU Servlet facade. A transparent byte relay: it never parses or
 * reserializes bodies, so SSE framing, UTF-8 splits and {@code [DONE]} reach the public
 * caller exactly as NARU wrote them. No retries: every route may be non-idempotent or a
 * stream, and the integration contract forbids mid-stream retries.
 */
public final class NaruHttpClient implements NaruFacade {
    private final HttpClient client;
    private final String host;
    private final int port;
    private final String basePath;
    private final String bearer;
    private final PeerCircuitBreaker breaker;

    public NaruHttpClient(HttpClient client, VertxProperties properties) {
        this.client = Objects.requireNonNull(client, "client");
        URI base = properties.naruHttpUrl();
        if (!"http".equalsIgnoreCase(base.getScheme()) || base.getHost() == null) {
            throw new IllegalArgumentException("naru-http-url must be an absolute http:// URL");
        }
        this.host = base.getHost();
        this.port = base.getPort() == -1 ? 80 : base.getPort();
        String path = base.getRawPath() == null ? "" : base.getRawPath();
        this.basePath = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        this.bearer = "Bearer " + properties.security().naruToken();
        VertxProperties.Peers peers = properties.peers();
        this.breaker = new PeerCircuitBreaker(
                peers.naruBreakerFailureThreshold(), peers.naruBreakerOpenDuration(), System::nanoTime);
    }

    /** Transport failures (no response at all) are the only thing the breaker counts. */
    private static final String CONNECTION_FAILED = "NARU connection failed";
    private static final String RESPONSE_FAILED = "NARU response failed";
    private static final String REQUEST_FAILED = "NARU request failed";

    @Override
    public CompletionStage<FacadeResponse> exchange(FacadeRequest request) {
        Objects.requireNonNull(request, "request");
        CompletableFuture<FacadeResponse> result = new CompletableFuture<>();
        // Phase 4 breaker: open after consecutive transport failures; HTTP answers (any status) and
        // anything after response headers (mid-stream) never count.
        if (!breaker.tryAcquire()) {
            result.completeExceptionally(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "NARU circuit open"));
            return result;
        }
        result.whenComplete((ignored, error) -> {
            if (error == null) {
                breaker.onSuccess();
            } else if (error instanceof PeerFailure failure && isTransportFailure(failure)) {
                breaker.onFailure();
            } else {
                breaker.onAbandoned(); // cancelled by the caller, or the public body failed
            }
        });
        RequestOptions options = new RequestOptions()
                .setMethod(HttpMethod.valueOf(request.method().name()))
                .setHost(host)
                .setPort(port)
                .setURI(basePath + request.path() + queryString(request));
        // Retry once, only for safe reads, and only when no connection could be made (no byte sent).
        boolean safeRead = request.method() == org.naruprof.vertx.contract.transport.HttpMethod.GET
                || request.method() == org.naruprof.vertx.contract.transport.HttpMethod.HEAD;
        connect(options, request, result, safeRead ? 2 : 1);
        return result;
    }

    private void connect(RequestOptions options, FacadeRequest request, CompletableFuture<FacadeResponse> result,
                         int attemptsLeft) {
        client.request(options)
                .onSuccess(httpRequest -> send(httpRequest, request, result))
                .onFailure(error -> {
                    if (attemptsLeft > 1 && !result.isDone()) {
                        connect(options, request, result, attemptsLeft - 1);
                    } else {
                        result.completeExceptionally(unavailable(CONNECTION_FAILED, error));
                    }
                });
    }

    private static boolean isTransportFailure(PeerFailure failure) {
        String message = failure.getMessage();
        return CONNECTION_FAILED.equals(message) || RESPONSE_FAILED.equals(message) || REQUEST_FAILED.equals(message);
    }

    private void send(
            HttpClientRequest httpRequest,
            FacadeRequest request,
            CompletableFuture<FacadeResponse> result) {
        // Caller cancelled the exchange (public caller left before peer headers): release NARU.
        result.whenComplete((ignored, error) -> {
            if (error instanceof java.util.concurrent.CancellationException) {
                httpRequest.reset();
            }
        });
        if (result.isCancelled()) {
            return;
        }
        PeerHeaders.request(request.headers())
                .forEach(header -> httpRequest.headers().add(header.name(), header.value()));
        httpRequest.putHeader("Authorization", bearer);
        httpRequest.response(response -> {
            if (response.failed()) {
                result.completeExceptionally(unavailable(RESPONSE_FAILED, response.cause()));
                return;
            }
            HttpClientResponse value = response.result();
            List<Header> headers = PeerHeaders.response(value.headers().entries().stream()
                    .map(entry -> new Header(entry.getKey(), entry.getValue()))
                    .toList());
            result.complete(new FacadeResponse(value.statusCode(), headers, new HttpResponseBody(value)));
        });
        httpRequest.exceptionHandler(error ->
                result.completeExceptionally(unavailable(REQUEST_FAILED, error)));
        if (PeerHeaders.hasBody(request.headers())) {
            // Not send(ReadStream): its pipe ENDS the request when the body fails, so a body cut
            // short (abandoned after an early answer, or a public upload error) would be framed as
            // complete and the pooled connection reused mid-body; the peer would then read the
            // next request as the rest of this one. A failed body must reset the request instead.
            if (!httpRequest.headers().contains("content-length")) {
                httpRequest.setChunked(true);
            }
            new RequestReadStream(request.body()).pipe()
                    .endOnFailure(false)
                    .to(httpRequest)
                    .onFailure(error -> {
                        httpRequest.reset();
                        result.completeExceptionally(unavailable("NARU request body failed", error));
                    });
        } else {
            // A bodyless public request stays bodyless: no spurious chunked framing upstream.
            httpRequest.end();
        }
    }

    private static String queryString(FacadeRequest request) {
        if (request.rawQuery() != null) {
            // Byte-exact: the public query string as received, never decoded and re-encoded.
            return request.rawQuery().isEmpty() ? "" : "?" + request.rawQuery();
        }
        if (request.query().isEmpty()) {
            return "";
        }
        StringBuilder value = new StringBuilder("?");
        request.query().forEach(parameter -> {
            if (value.length() > 1) {
                value.append('&');
            }
            value.append(encode(parameter.name())).append('=').append(encode(parameter.value()));
        });
        return value.toString();
    }

    /** RFC 3986 percent-encoding (space as %20), decoded identically by URLSearchParams. */
    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static PeerFailure unavailable(String message, Throwable error) {
        return new PeerFailure(PeerFailure.Kind.UNAVAILABLE, message, error);
    }

    private static byte[] toBytes(ByteBuffer value) {
        ByteBuffer copy = value.slice();
        byte[] bytes = new byte[copy.remaining()];
        copy.get(bytes);
        return bytes;
    }

    /** Java Flow request body → Vert.x ReadStream, demand-driven (one item per request). */
    private static final class RequestReadStream implements ReadStream<Buffer> {
        private final RequestBody body;
        private Flow.Subscription subscription;
        private Handler<Buffer> handler;
        private Handler<Void> endHandler;
        private Handler<Throwable> exceptionHandler;
        private boolean paused = true;
        private boolean subscribeStarted;
        private boolean completed;
        private Throwable failure;

        private RequestReadStream(RequestBody body) {
            this.body = body;
        }

        @Override
        public synchronized RequestReadStream handler(Handler<Buffer> handler) {
            this.handler = handler;
            // A pipe clears its handler on completion; that must never re-subscribe the body.
            if (handler == null || subscribeStarted) {
                return this;
            }
            subscribeStarted = true;
            body.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription value) {
                    synchronized (RequestReadStream.this) {
                        subscription = value;
                        if (!paused) {
                            value.request(1);
                        }
                    }
                }

                @Override
                public void onNext(ByteBuffer item) {
                    Handler<Buffer> current;
                    synchronized (RequestReadStream.this) {
                        current = RequestReadStream.this.handler;
                    }
                    if (current != null) {
                        current.handle(Buffer.buffer(toBytes(item)));
                    }
                    synchronized (RequestReadStream.this) {
                        if (!paused && subscription != null) {
                            subscription.request(1);
                        }
                    }
                }

                @Override
                public void onError(Throwable error) {
                    Handler<Throwable> current;
                    synchronized (RequestReadStream.this) {
                        failure = error;
                        current = exceptionHandler;
                    }
                    if (current != null) {
                        current.handle(error);
                    }
                }

                @Override
                public void onComplete() {
                    Handler<Void> current;
                    synchronized (RequestReadStream.this) {
                        completed = true;
                        current = endHandler;
                    }
                    if (current != null) {
                        current.handle(null);
                    }
                }
            });
            return this;
        }

        @Override
        public synchronized RequestReadStream pause() {
            paused = true;
            return this;
        }

        @Override
        public synchronized RequestReadStream resume() {
            paused = false;
            if (subscription != null) {
                subscription.request(1);
            }
            return this;
        }

        @Override
        public synchronized RequestReadStream fetch(long amount) {
            if (amount <= 0) {
                throw new IllegalArgumentException("fetch amount must be positive");
            }
            if (subscription != null) {
                subscription.request(amount);
            }
            return this;
        }

        @Override
        public RequestReadStream endHandler(Handler<Void> value) {
            boolean alreadyComplete;
            synchronized (this) {
                endHandler = value;
                alreadyComplete = completed;
            }
            if (alreadyComplete && value != null) {
                value.handle(null);
            }
            return this;
        }

        @Override
        public RequestReadStream exceptionHandler(Handler<Throwable> value) {
            Throwable alreadyFailed;
            synchronized (this) {
                exceptionHandler = value;
                alreadyFailed = failure;
            }
            if (alreadyFailed != null && value != null) {
                value.handle(alreadyFailed);
            }
            return this;
        }
    }

    /**
     * Vert.x response → Java Flow publisher with a bounded queue. The upstream socket is paused
     * at {@link #MAX_BUFFERED_CHUNKS} and resumed only on downstream demand. Cancelling before
     * the upstream ends resets the private request, which releases NARU's subscriber (a
     * detached view never aborts the turn; only the explicit abort routes do).
     */
    private static final class HttpResponseBody implements ResponseBody {
        private static final int MAX_BUFFERED_CHUNKS = 8;
        private final HttpClientResponse response;
        private final Queue<ByteBuffer> buffers = new ArrayDeque<>();
        private Flow.Subscriber<? super ByteBuffer> subscriber;
        private long demand;
        private boolean ended;
        private boolean terminal;
        private boolean cancelled;
        private boolean draining;
        private Throwable failure;

        private HttpResponseBody(HttpClientResponse response) {
            this.response = response;
            response.pause();
            response.handler(buffer -> {
                synchronized (this) {
                    if (cancelled) {
                        return;
                    }
                    buffers.add(ByteBuffer.wrap(buffer.getBytes()).asReadOnlyBuffer());
                    if (buffers.size() >= MAX_BUFFERED_CHUNKS) {
                        response.pause();
                    }
                    drain();
                }
            });
            response.exceptionHandler(error -> {
                synchronized (this) {
                    if (!ended) {
                        failure = error;
                    }
                    drain();
                }
            });
            response.endHandler(ignored -> {
                synchronized (this) {
                    ended = true;
                    drain();
                }
            });
        }

        @Override
        public synchronized void subscribe(Flow.Subscriber<? super ByteBuffer> value) {
            if (this.subscriber != null) {
                value.onSubscribe(new Flow.Subscription() {
                    @Override public void request(long amount) { }
                    @Override public void cancel() { }
                });
                value.onError(new IllegalStateException("response body supports one subscriber"));
                return;
            }
            this.subscriber = value;
            value.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long amount) {
                    synchronized (HttpResponseBody.this) {
                        if (terminal) {
                            return;
                        }
                        if (amount <= 0) {
                            failure = new IllegalArgumentException("subscription demand must be positive");
                        } else {
                            demand = demand + amount < 0 ? Long.MAX_VALUE : demand + amount;
                        }
                        drain();
                    }
                }

                @Override
                public void cancel() {
                    boolean reset;
                    synchronized (HttpResponseBody.this) {
                        reset = !ended && !terminal;
                        cancelled = true;
                        terminal = true;
                        buffers.clear();
                    }
                    if (reset) {
                        response.request().reset();
                    }
                }
            });
            drain();
        }

        private void drain() {
            if (subscriber == null || terminal || draining) {
                return;
            }
            draining = true;
            try {
                boolean again = true;
                while (again && !terminal) {
                    again = false;
                    while (demand > 0 && !buffers.isEmpty() && failure == null && !terminal) {
                        demand--;
                        subscriber.onNext(buffers.remove());
                    }
                    if (terminal) {
                        return;
                    }
                    if (failure != null) {
                        terminal = true;
                        buffers.clear();
                        subscriber.onError(failure);
                    } else if (ended && buffers.isEmpty()) {
                        terminal = true;
                        subscriber.onComplete();
                    } else if (!ended && demand > 0 && buffers.size() < MAX_BUFFERED_CHUNKS) {
                        int before = buffers.size();
                        response.resume();
                        // Re-entrant deliveries during resume() were queued, not drained.
                        again = buffers.size() != before || ended || failure != null;
                    }
                }
            } finally {
                draining = false;
            }
        }
    }
}
