package org.naruprof.vertx.contract.facade;

import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;

public interface PublicApplicationFacade {
    CompletionStage<FacadeResponse> forward(FacadeRequest request);

    CompletionStage<ProfileSummary> twinSummary();
}
