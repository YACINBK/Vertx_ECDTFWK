package org.naruprof.vertx.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.ResponseBody;

class TurnReattachmentFixtureTest {
    @Test
    void disconnectingOneViewDoesNotAbortTurnAndReattachedViewSettlesOnce() {
        TurnFixture fixture = new TurnFixture();

        View first = new View();
        fixture.response().body().subscribe(first);
        first.subscription.request(1);
        first.subscription.cancel();

        assertThat(first.events()).containsExactly("partial");
        assertThat(fixture.settled()).isFalse();

        View second = new View();
        fixture.response().body().subscribe(second);
        second.subscription.request(2);

        assertThat(second.events()).containsExactly("partial", "settled");
        assertThat(second.events().stream().filter("settled"::equals)).hasSize(1);
        assertThat(fixture.settled()).isTrue();
    }

    private static final class TurnFixture {
        private boolean settled;
        private boolean partialAvailable = true;

        private FacadeResponse response() {
            return new FacadeResponse(200, List.of(), body());
        }

        private ResponseBody body() {
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                private boolean cancelled;
                private boolean partialSent;
                private boolean settledSent;

                @Override
                public void request(long amount) {
                    if (cancelled || amount <= 0) {
                        return;
                    }
                    if (!partialSent && partialAvailable) {
                        partialSent = true;
                        subscriber.onNext(bytes("partial"));
                    }
                    if (!settledSent && amount > 1) {
                        settledSent = true;
                        settled = true;
                        subscriber.onNext(bytes("settled"));
                        subscriber.onComplete();
                    }
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
        }

        private boolean settled() {
            return settled;
        }
    }

    private static final class View implements Flow.Subscriber<ByteBuffer> {
        private final List<String> events = new ArrayList<>();
        private Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
        }

        @Override
        public void onNext(ByteBuffer item) {
            ByteBuffer copy = item.slice();
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            events.add(new String(bytes, StandardCharsets.UTF_8));
        }

        @Override
        public void onError(Throwable error) {
            throw new AssertionError(error);
        }

        @Override
        public void onComplete() {
        }

        private List<String> events() {
            return events;
        }
    }

    private static ByteBuffer bytes(String value) {
        return ByteBuffer.wrap(value.getBytes(StandardCharsets.UTF_8));
    }
}
