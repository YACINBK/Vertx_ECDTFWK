package org.naruprof.vertx.adapter;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.streams.ReadStream;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.Flow;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.springframework.stereotype.Component;

@Component
public final class PublicResponseWriter {
    public void write(HttpServerResponse response, FacadeResponse facadeResponse) {
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(facadeResponse, "facadeResponse");

        response.setStatusCode(facadeResponse.status());
        facadeResponse.headers().forEach(header -> response.putHeader(header.name(), header.value()));

        ResponseReadStream body = new ResponseReadStream(facadeResponse.body());
        response.closeHandler(ignored -> body.cancel());
        response.exceptionHandler(body::fail);
        response.send(body);
    }

    private static final class ResponseReadStream implements ReadStream<Buffer> {
        private final org.naruprof.vertx.contract.transport.ResponseBody body;
        private Flow.Subscription subscription;
        private io.vertx.core.Handler<Buffer> handler;
        private io.vertx.core.Handler<Void> endHandler;
        private io.vertx.core.Handler<Throwable> exceptionHandler;
        private boolean paused;
        private boolean started;
        private boolean cancelled;

        private ResponseReadStream(org.naruprof.vertx.contract.transport.ResponseBody body) {
            this.body = body;
        }

        @Override
        public synchronized ResponseReadStream handler(io.vertx.core.Handler<Buffer> handler) {
            this.handler = handler;
            if (!started) {
                started = true;
                body.subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        synchronized (ResponseReadStream.this) {
                            ResponseReadStream.this.subscription = subscription;
                            if (!paused && !cancelled) {
                                subscription.request(1);
                            }
                        }
                    }

                    @Override
                    public void onNext(ByteBuffer item) {
                        io.vertx.core.Handler<Buffer> currentHandler;
                        synchronized (ResponseReadStream.this) {
                            if (cancelled) {
                                return;
                            }
                            currentHandler = ResponseReadStream.this.handler;
                        }
                        currentHandler.handle(Buffer.buffer(toBytes(item)));
                        synchronized (ResponseReadStream.this) {
                            if (!paused && !cancelled) {
                                subscription.request(1);
                            }
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        fail(error);
                    }

                    @Override
                    public void onComplete() {
                        io.vertx.core.Handler<Void> currentEndHandler;
                        synchronized (ResponseReadStream.this) {
                            currentEndHandler = endHandler;
                        }
                        if (currentEndHandler != null) {
                            currentEndHandler.handle(null);
                        }
                    }
                });
            }
            return this;
        }

        @Override
        public synchronized ResponseReadStream pause() {
            paused = true;
            return this;
        }

        @Override
        public synchronized ResponseReadStream resume() {
            paused = false;
            if (subscription != null && !cancelled) {
                subscription.request(1);
            }
            return this;
        }

        @Override
        public synchronized ResponseReadStream fetch(long amount) {
            if (amount <= 0) {
                throw new IllegalArgumentException("fetch amount must be positive");
            }
            if (subscription != null && !paused && !cancelled) {
                subscription.request(amount);
            }
            return this;
        }

        @Override
        public synchronized ResponseReadStream endHandler(io.vertx.core.Handler<Void> handler) {
            endHandler = handler;
            return this;
        }

        @Override
        public synchronized ResponseReadStream exceptionHandler(io.vertx.core.Handler<Throwable> handler) {
            exceptionHandler = handler;
            return this;
        }

        private synchronized void cancel() {
            cancelled = true;
            if (subscription != null) {
                subscription.cancel();
            }
        }

        private synchronized void fail(Throwable error) {
            if (exceptionHandler != null && !cancelled) {
                exceptionHandler.handle(error);
            }
        }

        private static byte[] toBytes(ByteBuffer value) {
            ByteBuffer copy = value.slice();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            return bytes;
        }
    }
}
