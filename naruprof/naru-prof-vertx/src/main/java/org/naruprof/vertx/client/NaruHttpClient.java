package org.naruprof.vertx.client;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.streams.ReadStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.Objects;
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
import org.springframework.stereotype.Component;

@Component
public final class NaruHttpClient implements NaruFacade {
    private final HttpClient client;
    private final URI baseUri;

    public NaruHttpClient(io.vertx.core.http.HttpClient client, VertxProperties properties) {
        this.client = client;
        this.baseUri = properties.naruHttpUrl();
    }

    @Override
    public CompletionStage<FacadeResponse> exchange(FacadeRequest request) {
        Objects.requireNonNull(request, "request");
        CompletableFuture<FacadeResponse> result = new CompletableFuture<>();
        URI target = targetUri(request);
        client.request(toVertxMethod(request.method()), target.getPort(), target.getHost(), target.getRawPath()
                        + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery()))
                .onSuccess(httpRequest -> send(httpRequest, request, result))
                .onFailure(error -> result.completeExceptionally(failure("NARU request failed", error)));
        return result;
    }

    private void send(
            HttpClientRequest httpRequest,
            FacadeRequest request,
            CompletableFuture<FacadeResponse> result) {
        request.headers().forEach(header -> httpRequest.putHeader(header.name(), header.value()));
        httpRequest.response(response -> {
            if (response.failed()) {
                result.completeExceptionally(failure("NARU response failed", response.cause()));
                return;
            }
            HttpClientResponse value = response.result();
            List<Header> headers = value.headers().entries().stream()
                    .map(entry -> new Header(entry.getKey(), entry.getValue()))
                    .toList();
            result.complete(new FacadeResponse(value.statusCode(), headers, new HttpResponseBody(value)));
        });
        httpRequest.exceptionHandler(error ->
                result.completeExceptionally(failure("NARU response failed", error)));
        httpRequest.send(new RequestReadStream(request.body()))
                .onFailure(error -> result.completeExceptionally(
                        failure("NARU request body failed", error)));
    }

    private URI targetUri(FacadeRequest request) {
        StringBuilder value = new StringBuilder(baseUri.resolve(request.path()).toString());
        if (!request.query().isEmpty()) {
            value.append(value.indexOf("?") >= 0 ? '&' : '?');
            value.append(request.query().stream()
                    .map(parameter -> encode(parameter.name()) + "=" + encode(parameter.value()))
                    .reduce((left, right) -> left + "&" + right)
                    .orElseThrow());
        }
        return URI.create(value.toString());
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static HttpMethod toVertxMethod(org.naruprof.vertx.contract.transport.HttpMethod method) {
        return HttpMethod.valueOf(method.name());
    }

    private static PeerFailure failure(String message, Throwable error) {
        return new PeerFailure(PeerFailure.Kind.UNAVAILABLE, message, error);
    }

    private static byte[] toBytes(ByteBuffer value) {
        ByteBuffer copy = value.slice();
        byte[] bytes = new byte[copy.remaining()];
        copy.get(bytes);
        return bytes;
    }

    private static final class RequestReadStream implements ReadStream<Buffer> {
        private final RequestBody body;
        private Flow.Subscription subscription;
        private io.vertx.core.Handler<Buffer> handler;
        private io.vertx.core.Handler<Void> endHandler;
        private io.vertx.core.Handler<Throwable> exceptionHandler;
        private boolean paused = true;
        private boolean subscribed;
        private boolean completed;

        private RequestReadStream(RequestBody body) {
            this.body = body;
        }

        @Override
        public RequestReadStream handler(io.vertx.core.Handler<Buffer> handler) {
            this.handler = handler;
            body.subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) {
                    RequestReadStream.this.subscription = subscription;
                    subscribed = true;
                    if (!paused) {
                        subscription.request(1);
                    }
                }
                @Override public void onNext(ByteBuffer item) {
                    if (RequestReadStream.this.handler != null) {
                        RequestReadStream.this.handler.handle(Buffer.buffer(toBytes(item)));
                    }
                    synchronized (RequestReadStream.this) {
                        if (!paused) {
                            subscription.request(1);
                        }
                    }
                }
                @Override public void onError(Throwable throwable) {
                    if (exceptionHandler != null) exceptionHandler.handle(throwable);
                }
                @Override public void onComplete() {
                    synchronized (RequestReadStream.this) {
                        completed = true;
                        if (endHandler != null) {
                            endHandler.handle(null);
                        }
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
            if (subscribed) {
                subscription.request(1);
            }
            return this;
        }

        @Override
        public synchronized RequestReadStream fetch(long amount) {
            if (amount <= 0) {
                throw new IllegalArgumentException("fetch amount must be positive");
            }
            if (!paused && subscribed) {
                subscription.request(amount);
            }
            return this;
        }
        @Override public synchronized RequestReadStream endHandler(io.vertx.core.Handler<Void> handler) {
            this.endHandler = handler;
            if (completed) {
                handler.handle(null);
            }
            return this;
        }
        @Override public RequestReadStream exceptionHandler(io.vertx.core.Handler<Throwable> handler) {
            this.exceptionHandler = handler; return this;
        }
    }

    private static final class HttpResponseBody implements ResponseBody {
        private static final int MAX_BUFFERED_CHUNKS = 8;
        private final HttpClientResponse response;
        private final Queue<ByteBuffer> buffers = new ArrayDeque<>();
        private Flow.Subscriber<? super ByteBuffer> subscriber;
        private Flow.Subscription subscription;
        private long demand;
        private boolean ended;
        private boolean terminal;
        private Throwable failure;

        private HttpResponseBody(HttpClientResponse response) {
            this.response = response;
            response.pause();
            response.handler(buffer -> {
                synchronized (this) {
                    buffers.add(ByteBuffer.wrap(buffer.getBytes()).asReadOnlyBuffer());
                    if (buffers.size() >= MAX_BUFFERED_CHUNKS) {
                        response.pause();
                    }
                    drain();
                }
            });
            response.exceptionHandler(error -> {
                synchronized (this) {
                    failure = error;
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
        public synchronized void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (this.subscriber != null) {
                subscriber.onError(new IllegalStateException("response body supports one subscriber"));
                return;
            }
            this.subscriber = subscriber;
            this.subscription = new Flow.Subscription() {
                @Override public void request(long amount) {
                    synchronized (HttpResponseBody.this) {
                        if (amount <= 0) {
                            failure = new IllegalArgumentException("subscription demand must be positive");
                        } else {
                            demand = Math.min(Long.MAX_VALUE, demand + amount);
                            if (!ended && buffers.size() < MAX_BUFFERED_CHUNKS) {
                                response.resume();
                            }
                        }
                        drain();
                    }
                }
                @Override public void cancel() {
                    response.request().reset();
                    synchronized (HttpResponseBody.this) {
                        ended = true;
                        buffers.clear();
                    }
                }
            };
            subscriber.onSubscribe(subscription);
            drain();
        }

        private void drain() {
            if (subscriber == null || terminal) {
                return;
            }
            while (demand > 0 && !buffers.isEmpty() && failure == null) {
                demand--;
                subscriber.onNext(buffers.remove());
            }
            if (!ended && failure == null && demand > 0 && buffers.size() < MAX_BUFFERED_CHUNKS) {
                response.resume();
            }
            if (failure != null) {
                Throwable error = failure;
                terminal = true;
                subscriber.onError(error);
            } else if (ended && buffers.isEmpty()) {
                terminal = true;
                subscriber.onComplete();
            }
        }
    }
}
