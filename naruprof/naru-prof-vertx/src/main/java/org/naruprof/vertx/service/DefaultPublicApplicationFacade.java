package org.naruprof.vertx.service;

import java.util.Objects;
import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.springframework.stereotype.Service;

@Service
public final class DefaultPublicApplicationFacade implements PublicApplicationFacade {
    private final NaruFacade naru;
    private final TwinSummaryFacade twin;

    public DefaultPublicApplicationFacade(NaruFacade naru, TwinSummaryFacade twin) {
        this.naru = Objects.requireNonNull(naru, "naru");
        this.twin = Objects.requireNonNull(twin, "twin");
    }

    @Override
    public CompletionStage<FacadeResponse> forward(FacadeRequest request) {
        return naru.exchange(request);
    }

    @Override
    public CompletionStage<ProfileSummary> twinSummary() {
        return twin.summary();
    }
}
