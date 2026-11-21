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
    public FacadeRequest translate(RoutingContext context) {
        Objects.requireNonNull(context, "context");
        HttpServerRequest request = context.request();
        return new FacadeRequest(
                HttpMethod.valueOf(request.method().name()),
                request.path(),
                query(context.queryParams()),
                headers(request.headers()),
                body(request, Vertx.currentContext()));
    }

    private static List<QueryParameter> query(MultiMap values) {
        return values.entries().stream()
                .map(entry -> new QueryParameter(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static List<Header> headers(MultiMap values) {
        return values.entries().stream()
                .map(entry -> new Header(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static RequestBody body(HttpServerRequest request, Context requestContext) {
        RequestPublisher publisher = new RequestPublisher(request, requestContext);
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

        private RequestPublisher(
                HttpServerRequest request,
                Context requestContext) {
            this.request = request;
            this.requestContext = requestContext;
        }

        private void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            this.subscriber = subscriber;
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
            if (cancelled || !installed || pendingDemand == 0) {
                return;
            }
            long demand = pendingDemand;
            pendingDemand = 0;
            request.fetch(demand);
        }

        private synchronized void onComplete() {
            completed = true;
            if (subscriber != null) {
                subscriber.onComplete();
            }
        }

        private synchronized void onError(Throwable error) {
            failure = error;
            if (subscriber != null) {
                subscriber.onError(error);
            }
        }

        private void onBuffer(Buffer buffer) {
            if (!cancelled && subscriber != null) {
                subscriber.onNext(ByteBuffer.wrap(buffer.getBytes()).asReadOnlyBuffer());
            }
        }
    }
}
