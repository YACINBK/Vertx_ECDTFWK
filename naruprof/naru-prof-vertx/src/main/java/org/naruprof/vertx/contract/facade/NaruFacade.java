package org.naruprof.vertx.contract.facade;

import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;

public interface NaruFacade {
    CompletionStage<FacadeResponse> exchange(FacadeRequest request);
}
