package org.naruprof.vertx.client;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;
import org.springframework.stereotype.Component;

@Component
public final class TwinHttpClient implements TwinSummaryFacade {
    private final HttpClient client;
    private final URI baseUri;
    private final String profileId;
    private final String token;

    public TwinHttpClient(HttpClient client, VertxProperties properties) {
        this.client = client;
        this.baseUri = properties.twinUrl();
        this.profileId = properties.profileId();
        this.token = properties.vertxToTwinToken();
    }

    @Override
    public CompletionStage<ProfileSummary> summary() {
        CompletableFuture<ProfileSummary> result = new CompletableFuture<>();
        URI target = baseUri.resolve("/internal/v1/profiles/" + encode(profileId) + "/summary");
        client.request(io.vertx.core.http.HttpMethod.GET, target.getPort(), target.getHost(), target.getRawPath())
                .onSuccess(request -> {
                    request.putHeader("Authorization", "Bearer " + token);
                    request.response(response -> handleResponse(response, result));
                    request.exceptionHandler(error -> result.completeExceptionally(
                            new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin request failed", error)));
                    request.end();
                })
                .onFailure(error -> result.completeExceptionally(
                        new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin request failed", error)));
        return result;
    }

    private static void handleResponse(
            io.vertx.core.AsyncResult<HttpClientResponse> outcome,
            CompletableFuture<ProfileSummary> result) {
        if (outcome.failed()) {
            result.completeExceptionally(
                    new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin response failed", outcome.cause()));
            return;
        }
        HttpClientResponse response = outcome.result();
        response.body().onSuccess(body -> {
            String payload = body.toString();
            if (response.statusCode() == 503) {
                result.completeExceptionally(new PeerFailure(
                        PeerFailure.Kind.UNAVAILABLE, "Twin unavailable: " + payload));
            } else if (response.statusCode() == 404) {
                result.completeExceptionally(new PeerFailure(
                        PeerFailure.Kind.NOT_FOUND, "Twin profile missing: " + payload));
            } else if (response.statusCode() != 200) {
                result.completeExceptionally(new PeerFailure(
                        PeerFailure.Kind.INVALID_RESPONSE,
                        "Unexpected twin status " + response.statusCode() + ": " + payload));
            } else {
                try {
                    result.complete(toSummary(new JsonObject(payload)));
                } catch (RuntimeException error) {
                    result.completeExceptionally(new PeerFailure(
                            PeerFailure.Kind.INVALID_RESPONSE, "Invalid twin summary", error));
                }
            }
        }).onFailure(error -> result.completeExceptionally(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin body failed", error)));
    }

    private static ProfileSummary toSummary(JsonObject json) {
        return new ProfileSummary(
                json.getString("profileId"),
                json.getString("sequence"),
                json.getString("teachingSessions"),
                json.getString("practiceSessions"),
                json.getString("propositions"),
                json.getString("reasoningChains"));
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
