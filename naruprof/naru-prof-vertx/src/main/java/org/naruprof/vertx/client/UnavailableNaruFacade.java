package org.naruprof.vertx.client;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;

public final class UnavailableNaruFacade implements NaruFacade {
    @Override
    public CompletionStage<FacadeResponse> exchange(FacadeRequest request) {
        Objects.requireNonNull(request, "request");
        return CompletableFuture.failedFuture(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "NARU HTTP client is not configured"));
    }
}
