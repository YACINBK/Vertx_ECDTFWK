package org.naruprof.vertx.adapter;

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.HttpMethod;
import org.naruprof.vertx.contract.transport.QueryParameter;
import org.naruprof.vertx.contract.transport.RequestBody;
import org.springframework.stereotype.Component;

@Component
public final class PublicRequestTranslator {
    private static final String PROGRESS = "naruprof.bodyProgress";

    /**
     * True when the public request body (if any) was relayed in full: it completed, or every byte
     * of its declared Content-Length was relayed. False after an overflow, when the body was
     * never read (e.g. refused before forwarding), or when a chunked body was cut short.
     */
    public static boolean bodyFullyRelayed(RoutingContext context) {
        HttpServerRequest request = context.request();
        String transfer = request.getHeader("transfer-encoding");
        String length = request.getHeader("content-length");
        long declared;
        try {
            declared = length == null ? -1 : Long.parseLong(length.trim());
        } catch (NumberFormatException malformed) {
            return false;
        }
        if (transfer == null && declared <= 0) {
            return true; // bodyless
        }
        RequestPublisher progress = context.get(PROGRESS);
        return progress != null && progress.fullyRelayed(transfer == null ? declared : -1);
    }
    /**
     * The public answer is complete but the body was not fully relayed: fail the body stream so
     * the private upstream request is reset instead of being left half-sent.
     */
    public static void abandonBody(RoutingContext context) {
        RequestPublisher progress = context.get(PROGRESS);
        if (progress != null) {
            progress.abandon();
        }
    }

    public FacadeRequest translate(RoutingContext context) {
        return translate(context, Long.MAX_VALUE, () -> { });
    }

    /**
     * Translates with a streaming body bound. Bytes are relayed up to and including the chunk
     * that makes the total exceed {@code maxBytes} (so the peer can see the overflow and refuse
     * as the source does); after that the public body is paused, nothing more is relayed, the
     * body never completes, and {@code onOverflow} runs once.
     */
    public FacadeRequest translate(RoutingContext context, long maxBytes, Runnable onOverflow) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(onOverflow, "onOverflow");
        HttpServerRequest request = context.request();
        return new FacadeRequest(
                HttpMethod.valueOf(request.method().name()),
                request.path(),
                query(context),
                request.query(),
                headers(request.headers()),
                body(context, Vertx.currentContext(), maxBytes, onOverflow));
    }

    /** Decoded view only; the raw query is what peers receive, so a malformed one is NARU's call. */
    private static List<QueryParameter> query(RoutingContext context) {
        MultiMap values;
        try {
            values = context.queryParams();
        } catch (RuntimeException malformed) {
            return List.of();
        }
        return values.entries().stream()
                .map(entry -> new QueryParameter(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static List<Header> headers(MultiMap values) {
        return values.entries().stream()
                .map(entry -> new Header(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static RequestBody body(RoutingContext context, Context requestContext, long maxBytes,
                                    Runnable onOverflow) {
        RequestPublisher publisher = new RequestPublisher(context.request(), requestContext, maxBytes, onOverflow);
        context.put(PROGRESS, publisher);
        publisher.install();
        return publisher::subscribe;
    }

    private static final class RequestPublisher {
        private final HttpServerRequest request;
        private final Context requestContext;
        private Flow.Subscriber<? super ByteBuffer> subscriber;
        private boolean cancelled;
        private boolean installed;
        private boolean completed;
        private Throwable failure;
        private long pendingDemand;
        private final long maxBytes;
        private final Runnable onOverflow;
        private long received;
        private boolean overflowed;

        private RequestPublisher(
                HttpServerRequest request,
                Context requestContext,
                long maxBytes,
                Runnable onOverflow) {
            this.request = request;
            this.requestContext = requestContext;
            this.maxBytes = maxBytes;
            this.onOverflow = onOverflow;
        }

        void abandon() {
            Flow.Subscriber<? super ByteBuffer> current;
            synchronized (this) {
                if (completed || failure != null || subscriber == null) {
                    cancelled = true;
                    return;
                }
                cancelled = true;
                failure = new java.util.concurrent.CancellationException("public request body abandoned");
                current = subscriber;
            }
            current.onError(failure);
        }

        synchronized boolean fullyRelayed(long declaredLength) {
            if (overflowed) {
                return false;
            }
            return completed || (declaredLength >= 0 && received >= declaredLength);
        }

        private void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            synchronized (this) {
                if (this.subscriber != null) {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        @Override public void request(long amount) { }
                        @Override public void cancel() { }
                    });
                    subscriber.onError(new IllegalStateException("request body supports one subscriber"));
                    return;
                }
                this.subscriber = subscriber;
            }
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long amount) {
                    if (amount <= 0) {
                        subscriber.onError(new IllegalArgumentException(
                                "subscription demand must be positive"));
                        return;
                    }
                    synchronized (RequestPublisher.this) {
                        if (!cancelled) {
                            pendingDemand = Math.min(Long.MAX_VALUE, pendingDemand + amount);
                        }
                    }
                    fetchPendingOnRequestContext();
                }

                @Override
                public void cancel() {
                    synchronized (RequestPublisher.this) {
                        cancelled = true;
                    }
                    if (requestContext == null) {
                        request.pause();
                    } else {
                        requestContext.runOnContext(ignored -> request.pause());
                    }
                }
            });
            if (completed) {
                subscriber.onComplete();
            } else if (failure != null) {
                subscriber.onError(failure);
            }
        }

        private synchronized void install() {
            if (installed || cancelled) {
                return;
            }
            request.pause();
            request.handler(this::onBuffer);
            request.endHandler(ignored -> onComplete());
            request.exceptionHandler(this::onError);
            installed = true;
        }

        private void fetchPendingOnRequestContext() {
            if (requestContext == null) {
                fetchPending();
            } else {
                requestContext.runOnContext(ignored -> fetchPending());
            }
        }

        private synchronized void fetchPending() {
            if (cancelled || overflowed || !installed || pendingDemand == 0) {
                return;
            }
            long demand = pendingDemand;
            pendingDemand = 0;
            request.fetch(demand);
        }

        private synchronized void onComplete() {
            if (overflowed) {
                return; // the body is deliberately left incomplete after an overflow
            }
            completed = true;
            if (subscriber != null) {
                subscriber.onComplete();
            }
        }

        private synchronized void onError(Throwable error) {
            if (overflowed) {
                return;
            }
            failure = error;
            if (subscriber != null) {
                subscriber.onError(error);
            }
        }

        private void onBuffer(Buffer buffer) {
            boolean crossed;
            synchronized (this) {
                if (cancelled || overflowed || subscriber == null) {
                    return;
                }
                received += buffer.length();
                crossed = received > maxBytes;
                if (crossed) {
                    overflowed = true;
                    request.pause();
                }
            }
            // The crossing chunk is still relayed: the peer must see more than the limit.
            subscriber.onNext(ByteBuffer.wrap(buffer.getBytes()).asReadOnlyBuffer());
            if (crossed) {
                onOverflow.run();
            }
        }
    }
}
