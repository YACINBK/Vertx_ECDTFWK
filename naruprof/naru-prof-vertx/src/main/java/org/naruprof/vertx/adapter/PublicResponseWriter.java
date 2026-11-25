package org.naruprof.vertx.adapter;

import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.streams.ReadStream;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.Flow;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.ResponseBody;
import org.springframework.stereotype.Component;

/**
 * Writes a facade response to the public connection as a transparent, flow-controlled relay.
 *
 * <ul>
 *   <li>Each upstream chunk is written as soon as it arrives (SSE frames flush incrementally).</li>
 *   <li>Downstream close or socket error cancels the upstream body, releasing the peer stream.</li>
 *   <li>An upstream failure after headers resets the public connection instead of ending it
 *       cleanly, so the renderer sees a transport failure and runs its bounded recovery rather
 *       than mistaking a truncated stream for a complete one.</li>
 * </ul>
 */
@Component
public final class PublicResponseWriter {
    public void write(HttpServerResponse response, FacadeResponse facadeResponse) {
        write(response, facadeResponse, null);
    }

    /**
     * @param alsoOnClose extra close callback; Vert.x keeps a single close handler per response,
     *                    so callers that need their own (e.g. access logging) chain it here.
     */
    public void write(HttpServerResponse response, FacadeResponse facadeResponse, Runnable alsoOnClose) {
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(facadeResponse, "facadeResponse");

        ResponseReadStream body = new ResponseReadStream(facadeResponse.body());
        if (response.closed()) {
            // The caller left while we waited for peer headers: release the upstream at once.
            body.cancel();
            return;
        }
        response.setStatusCode(facadeResponse.status());
        facadeResponse.headers().forEach(header -> response.headers().add(header.name(), header.value()));
        int status = facadeResponse.status();
        boolean bodyless = status < 200 || status == 204 || status == 304;
        if (!bodyless && !response.headers().contains("content-length")) {
            response.setChunked(true);
        }
        response.closeHandler(ignored -> {
            body.cancel();
            if (alsoOnClose != null) {
                alsoOnClose.run();
            }
        });
        response.exceptionHandler(ignored -> body.cancel());
        body.pipe()
                .endOnFailure(false)
                .to(response)
                .onFailure(error -> {
                    body.cancel();
                    if (!response.ended() && !response.closed()) {
                        response.reset();
                    }
                    // A reset fires neither the end nor the close handler: report the exchange here
                    // (the access-log hook is idempotent).
                    if (alsoOnClose != null) {
                        alsoOnClose.run();
                    }
                });
    }

    /** Java Flow body → Vert.x ReadStream, one item requested per delivered chunk. */
    private static final class ResponseReadStream implements ReadStream<Buffer> {
        private final ResponseBody body;
        private Flow.Subscription subscription;
        private Handler<Buffer> handler;
        private Handler<Void> endHandler;
        private Handler<Throwable> exceptionHandler;
        private boolean paused;
        private boolean started;
        private boolean cancelled;
        private boolean terminated;
        private boolean outstanding;
        private boolean completedEarly;
        private Throwable failedEarly;

        private ResponseReadStream(ResponseBody body) {
            this.body = body;
        }

        @Override
        public ResponseReadStream handler(Handler<Buffer> value) {
            boolean subscribe;
            synchronized (this) {
                handler = value;
                // A pipe clears its handler on completion; that must not re-subscribe the body.
                subscribe = value != null && !started && !cancelled;
                started |= subscribe;
            }
            if (subscribe) {
                body.subscribe(new Subscriber());
            }
            return this;
        }

        @Override
        public ResponseReadStream pause() {
            synchronized (this) {
                paused = true;
            }
            return this;
        }

        @Override
        public ResponseReadStream resume() {
            synchronized (this) {
                paused = false;
            }
            requestNext();
            return this;
        }

        @Override
        public ResponseReadStream fetch(long amount) {
            if (amount <= 0) {
                throw new IllegalArgumentException("fetch amount must be positive");
            }
            synchronized (this) {
                paused = false;
            }
            requestNext();
            return this;
        }

        @Override
        public ResponseReadStream endHandler(Handler<Void> value) {
            boolean fire;
            synchronized (this) {
                endHandler = value;
                fire = completedEarly && value != null;
                completedEarly &= !fire;
            }
            if (fire) {
                value.handle(null);
            }
            return this;
        }

        @Override
        public ResponseReadStream exceptionHandler(Handler<Throwable> value) {
            Throwable fire;
            synchronized (this) {
                exceptionHandler = value;
                fire = value != null ? failedEarly : null;
                if (fire != null) {
                    failedEarly = null;
                }
            }
            if (fire != null) {
                value.handle(fire);
            }
            return this;
        }

        void cancel() {
            Flow.Subscription current;
            synchronized (this) {
                if (cancelled || terminated) {
                    return;
                }
                cancelled = true;
                current = subscription;
            }
            if (current != null) {
                current.cancel();
            } else if (!started) {
                // Never subscribed (caller gone before headers): subscribe only to cancel.
                synchronized (this) {
                    started = true;
                }
                body.subscribe(new Flow.Subscriber<>() {
                    @Override public void onSubscribe(Flow.Subscription value) { value.cancel(); }
                    @Override public void onNext(ByteBuffer item) { }
                    @Override public void onError(Throwable error) { }
                    @Override public void onComplete() { }
                });
            }
        }

        /** Keeps at most one item in flight; never calls into the publisher while holding our lock. */
        private void requestNext() {
            Flow.Subscription current;
            synchronized (this) {
                if (paused || cancelled || terminated || outstanding || subscription == null) {
                    return;
                }
                outstanding = true;
                current = subscription;
            }
            current.request(1);
        }

        private final class Subscriber implements Flow.Subscriber<ByteBuffer> {
            @Override
            public void onSubscribe(Flow.Subscription value) {
                boolean cancelNow;
                synchronized (ResponseReadStream.this) {
                    subscription = value;
                    cancelNow = cancelled;
                }
                if (cancelNow) {
                    value.cancel();
                } else {
                    requestNext();
                }
            }

            @Override
            public void onNext(ByteBuffer item) {
                Handler<Buffer> current;
                synchronized (ResponseReadStream.this) {
                    outstanding = false;
                    if (cancelled || terminated) {
                        return;
                    }
                    current = handler;
                }
                if (current != null) {
                    current.handle(Buffer.buffer(toBytes(item)));
                }
                requestNext();
            }

            @Override
            public void onError(Throwable error) {
                Handler<Throwable> current;
                synchronized (ResponseReadStream.this) {
                    if (cancelled || terminated) {
                        return;
                    }
                    terminated = true;
                    current = exceptionHandler;
                    if (current == null) {
                        failedEarly = error;
                    }
                }
                if (current != null) {
                    current.handle(error);
                }
            }

            @Override
            public void onComplete() {
                Handler<Void> current;
                synchronized (ResponseReadStream.this) {
                    if (cancelled || terminated) {
                        return;
                    }
                    terminated = true;
                    current = endHandler;
                    if (current == null) {
                        completedEarly = true;
                    }
                }
                if (current != null) {
                    current.handle(null);
                }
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
