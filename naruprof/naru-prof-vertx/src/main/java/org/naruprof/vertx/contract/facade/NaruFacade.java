package org.naruprof.vertx.contract.facade;

import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;

public interface NaruFacade {
    /**
     * Completes when the peer's response headers arrive; the body streams afterwards.
     * Cancelling the returned stage's {@code CompletableFuture} before completion abandons the
     * exchange and must release the private peer request.
     */
    CompletionStage<FacadeResponse> exchange(FacadeRequest request);
}
