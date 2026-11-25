package org.naruprof.vertx.client;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;

/**
 * Private client for {@code GET /internal/v1/profiles/{profileId}/summary}. The profile comes
 * only from trusted startup configuration. The read is safe, so a transport failure before any
 * response is retried once inside a single bounded deadline. A twin 404/503 is an answer, not a
 * transport failure: it is never retried and never trips the breaker.
 */
public final class TwinHttpClient implements TwinSummaryFacade {
    private static final int MAX_ATTEMPTS = 2;

    private final Vertx vertx;
    private final HttpClient client;
    private final String host;
    private final int port;
    private final String uri;
    private final String profileId;
    private final String bearer;
    private final long deadlineMillis;
    private final PeerCircuitBreaker breaker;

    public TwinHttpClient(Vertx vertx, HttpClient client, VertxProperties properties) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.client = Objects.requireNonNull(client, "client");
        URI base = properties.twinUrl();
        if (!"http".equalsIgnoreCase(base.getScheme()) || base.getHost() == null) {
            throw new IllegalArgumentException("twin-url must be an absolute http:// URL");
        }
        this.host = base.getHost();
        this.port = base.getPort() == -1 ? 80 : base.getPort();
        String basePath = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        this.profileId = properties.profileId();
        this.uri = basePath + "/internal/v1/profiles/" + encodeSegment(profileId) + "/summary";
        this.bearer = "Bearer " + properties.security().twinToken();
        VertxProperties.Peers peers = properties.peers();
        this.deadlineMillis = peers.twinDeadline().toMillis();
        this.breaker = new PeerCircuitBreaker(
                peers.twinBreakerFailureThreshold(), peers.twinBreakerOpenDuration(), System::nanoTime);
    }

    @Override
    public CompletionStage<ProfileSummary> summary() {
        CompletableFuture<ProfileSummary> result = new CompletableFuture<>();
        if (!breaker.tryAcquire()) {
            result.completeExceptionally(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin circuit open"));
            return result;
        }
        long deadline = System.nanoTime() + deadlineMillis * 1_000_000L;
        long timer = vertx.setTimer(deadlineMillis, ignored -> result.completeExceptionally(
                new PeerFailure(PeerFailure.Kind.DEADLINE_EXCEEDED, "Twin deadline exceeded")));
        result.whenComplete((summary, error) -> {
            vertx.cancelTimer(timer);
            if (error == null || isAnswer(error)) {
                breaker.onSuccess();
            } else {
                breaker.onFailure();
            }
        });
        attempt(result, 1, deadline);
        return result;
    }

    private void attempt(CompletableFuture<ProfileSummary> result, int attempt, long deadline) {
        long remainingMillis = (deadline - System.nanoTime()) / 1_000_000L;
        if (result.isDone() || remainingMillis <= 0) {
            return;
        }
        AtomicBoolean responded = new AtomicBoolean();
        RequestOptions options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setHost(host)
                .setPort(port)
                .setURI(uri)
                .setIdleTimeout(remainingMillis)
                .putHeader("Authorization", bearer)
                .putHeader("Accept", "application/json");
        client.request(options)
                .onSuccess(request -> {
                    result.whenComplete((ignored, error) -> {
                        if (!responded.get()) {
                            request.reset();
                        }
                    });
                    request.response(outcome -> {
                        if (outcome.failed()) {
                            // No response yet (connection error or idle timeout): same policy
                            // as a request failure: retry within the deadline, else classify.
                            if (responded.compareAndSet(false, true)) {
                                retryOrFail(result, attempt, deadline, outcome.cause());
                            }
                            return;
                        }
                        responded.set(true);
                        handleResponse(outcome.result(), result);
                    });
                    request.exceptionHandler(error -> {
                        if (responded.compareAndSet(false, true)) {
                            retryOrFail(result, attempt, deadline, error);
                        }
                    });
                    request.end();
                })
                .onFailure(error -> retryOrFail(result, attempt, deadline, error));
    }

    private void retryOrFail(CompletableFuture<ProfileSummary> result, int attempt, long deadline, Throwable error) {
        boolean expired = System.nanoTime() >= deadline
                || error instanceof java.util.concurrent.TimeoutException
                || error instanceof io.netty.handler.timeout.TimeoutException;
        if (expired) {
            // The per-attempt idle timeout and the overall deadline race; both mean "deadline".
            result.completeExceptionally(
                    new PeerFailure(PeerFailure.Kind.DEADLINE_EXCEEDED, "Twin deadline exceeded", error));
        } else if (attempt < MAX_ATTEMPTS) {
            attempt(result, attempt + 1, deadline);
        } else {
            result.completeExceptionally(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin request failed", error));
        }
    }

    private void handleResponse(HttpClientResponse response, CompletableFuture<ProfileSummary> result) {
        response.body().onSuccess(body -> {
            int status = response.statusCode();
            if (status == 503) {
                result.completeExceptionally(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "twin_unavailable"));
            } else if (status == 404) {
                result.completeExceptionally(new PeerFailure(PeerFailure.Kind.NOT_FOUND, "twin_missing"));
            } else if (status == 401 || status == 403) {
                result.completeExceptionally(new PeerFailure(
                        PeerFailure.Kind.AUTHENTICATION, "Twin refused the Vert.x credential: " + status));
            } else if (status != 200) {
                result.completeExceptionally(new PeerFailure(
                        PeerFailure.Kind.INVALID_RESPONSE, "Unexpected twin status " + status));
            } else {
                try {
                    ProfileSummary summary = toSummary(new JsonObject(body));
                    if (!summary.profileId().equals(profileId)) {
                        throw new IllegalArgumentException("twin answered for a different profile");
                    }
                    result.complete(summary);
                } catch (RuntimeException error) {
                    result.completeExceptionally(new PeerFailure(
                            PeerFailure.Kind.INVALID_RESPONSE, "Invalid twin summary", error));
                }
            }
        }).onFailure(error -> result.completeExceptionally(
                new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "Twin body failed", error)));
    }

    /** 404/503 are definitive peer answers; they do not indicate a broken peer connection. */
    private static boolean isAnswer(Throwable error) {
        Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
        return cause instanceof PeerFailure failure
                && ((failure.kind() == PeerFailure.Kind.NOT_FOUND)
                        || (failure.kind() == PeerFailure.Kind.UNAVAILABLE
                                && "twin_unavailable".equals(failure.getMessage())));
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

    private static String encodeSegment(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
