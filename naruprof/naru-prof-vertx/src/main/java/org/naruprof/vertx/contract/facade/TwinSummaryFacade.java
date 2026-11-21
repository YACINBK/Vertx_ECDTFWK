package org.naruprof.vertx.contract.facade;

import java.util.concurrent.CompletionStage;

public interface TwinSummaryFacade {
    CompletionStage<ProfileSummary> summary();
}
