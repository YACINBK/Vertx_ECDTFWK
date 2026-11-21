package org.naruprof.vertx.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.HttpMethod;
import org.naruprof.vertx.contract.transport.RequestBody;
import org.naruprof.vertx.contract.transport.ResponseBody;

class DefaultPublicApplicationFacadeTest {
    private static final RequestBody EMPTY_REQUEST = subscriber -> subscriber.onComplete();
    private static final ResponseBody EMPTY_RESPONSE = subscriber -> subscriber.onComplete();

    @Test
    void forwardsRequestsToNaruWithoutChangingTheContract() throws Exception {
        FacadeResponse expected = new FacadeResponse(204, List.of(), EMPTY_RESPONSE);
        NaruFacade naru = request -> CompletableFuture.completedFuture(expected);
        TwinSummaryFacade twin = () -> CompletableFuture.failedFuture(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "unused"));
        DefaultPublicApplicationFacade facade = new DefaultPublicApplicationFacade(naru, twin);

        FacadeResponse actual = facade.forward(new FacadeRequest(
                HttpMethod.GET, "/api/chats", List.of(), List.of(), EMPTY_REQUEST)).toCompletableFuture().get();

        assertThat(actual).isSameAs(expected);
    }

    @Test
    void propagatesTwinFailuresInsteadOfReturningAPlaceholder() {
        PeerFailure expected = new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "twin unavailable");
        NaruFacade naru = request -> CompletableFuture.failedFuture(expected);
        TwinSummaryFacade twin = () -> CompletableFuture.failedFuture(expected);
        DefaultPublicApplicationFacade facade = new DefaultPublicApplicationFacade(naru, twin);

        CompletionStage<ProfileSummary> result = facade.twinSummary();

        assertThatThrownBy(result.toCompletableFuture()::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseReference(expected);
    }

}
