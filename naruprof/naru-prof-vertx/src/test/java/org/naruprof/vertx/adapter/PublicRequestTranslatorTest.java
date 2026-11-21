package org.naruprof.vertx.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.contract.transport.FacadeRequest;

class PublicRequestTranslatorTest {
    @Test
    void preservesMethodPathOrderedQueryAndDuplicateHeaders() {
        RoutingContext context = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(context.request()).thenReturn(request);
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap()
                .add("mode", "teaching")
                .add("mode", "stream"));
        when(request.method()).thenReturn(HttpMethod.POST);
        when(request.path()).thenReturn("/api/chat");
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap()
                .add("X-Test", "one")
                .add("X-Test", "two"));

        FacadeRequest translated = new PublicRequestTranslator().translate(context);

        assertThat(translated.method()).isEqualTo(
                org.naruprof.vertx.contract.transport.HttpMethod.POST);
        assertThat(translated.path()).isEqualTo("/api/chat");
        assertThat(translated.query()).extracting(value -> value.value())
                .containsExactly("teaching", "stream");
        assertThat(translated.headers()).extracting(value -> value.value())
                .containsExactly("one", "two");
    }

    @Test
    void mapsFlowDemandToIncomingRequestFetch() {
        RoutingContext context = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(context.request()).thenReturn(request);
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.POST);
        when(request.path()).thenReturn("/api/chat");
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());

        FacadeRequest translated = new PublicRequestTranslator().translate(context);
        List<ByteBuffer> received = new ArrayList<>();
        translated.body().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(2);
            }

            @Override
            public void onNext(ByteBuffer item) {
                received.add(item);
            }

            @Override public void onError(Throwable error) { throw new AssertionError(error); }
            @Override public void onComplete() { }
        });

        org.mockito.Mockito.verify(request).pause();
        org.mockito.Mockito.verify(request).fetch(2);
    }
}
