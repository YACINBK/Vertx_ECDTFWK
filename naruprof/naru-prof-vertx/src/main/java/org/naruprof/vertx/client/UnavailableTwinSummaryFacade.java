package org.naruprof.vertx.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;

public final class UnavailableTwinSummaryFacade implements TwinSummaryFacade {
    @Override
    public CompletionStage<ProfileSummary> summary() {
        return CompletableFuture.failedFuture(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin summary client is not configured"));
    }
}
