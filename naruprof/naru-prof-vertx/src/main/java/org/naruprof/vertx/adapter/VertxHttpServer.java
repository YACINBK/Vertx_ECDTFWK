package org.naruprof.vertx.adapter;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import java.util.regex.Pattern;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Public Vert.x Web adapter. It authenticates the hop and enforces the original public-boundary
 * policy, then relays every {@code /api} request to NARU unchanged. It makes no application
 * decision: admission, validation, method refusal and canonical outcomes belong to NARU. The one
 * Vert.x-owned route is the additional read-only twin summary.
 */
@Component
public final class VertxHttpServer implements SmartLifecycle {
    private static final Logger ACCESS = LoggerFactory.getLogger("naruprof.vertx.access");
    private static final Logger LOG = LoggerFactory.getLogger(VertxHttpServer.class);
    private static final Pattern CORRELATION = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String TWIN_ROUTE = "/api/naruprof/twin/summary";
    private static final String ACCESS_LOG = "naruprof.accessLog";
    /** Bound for draining an unread public body after an early answer (cf. nginx lingering_timeout). */
    private static final long LINGER_MILLIS = 5_000;

    private final Vertx vertx;
    private final VertxProperties properties;
    private final PublicApplicationFacade facade;
    private final PublicRequestTranslator requestTranslator;
    private final PublicResponseWriter responseWriter;
    private final PublicAccessPolicy accessPolicy;
    private final long uploadGraceMillis;
    private volatile HttpServer server;
    private volatile boolean running;
    private volatile boolean routesInstalled;

    public VertxHttpServer(
            Vertx vertx,
            VertxProperties properties,
            PublicApplicationFacade facade,
            PublicRequestTranslator requestTranslator,
            PublicResponseWriter responseWriter) {
        this.vertx = vertx;
        this.properties = properties;
        this.facade = facade;
        this.requestTranslator = requestTranslator;
        this.responseWriter = responseWriter;
        this.accessPolicy = new PublicAccessPolicy(properties.security());
        this.uploadGraceMillis = properties.peers().uploadRefusalGrace().toMillis();
    }

    @Override
    public void start() {
        if (running) {
            return;
        }
        Router router = Router.router(vertx);
        // Private management surface: Kong never routes /internal to the public origin.
        router.get("/internal/health/live").handler(context -> json(context.response(), 200, "{\"status\":\"live\"}"));
        router.get("/internal/health/ready").handler(context -> json(context.response(),
                routesInstalled ? 200 : 503,
                routesInstalled ? "{\"status\":\"ready\"}" : "{\"status\":\"starting\"}"));
        if (properties.demoEnabled()) {
            router.get("/demo").handler(context -> context.response()
                    .putHeader("content-type", "text/html; charset=utf-8")
                    .putHeader("cache-control", "no-store")
                    .setStatusCode(200)
                    .end(DemoPage.content()));
        }
        router.routeWithRegex("^/api(?:/.*)?$").handler(this::admit);
        router.routeWithRegex("^/api(?:/.*)?$").handler(this::dispatch);

        try {
            // listen(port) alone binds 0.0.0.0 and ignores the options host; pass both explicitly.
            server = vertx.createHttpServer(new HttpServerOptions().setHost(properties.host()))
                    .requestHandler(router)
                    .listen(properties.port(), properties.host())
                    .toCompletionStage().toCompletableFuture()
                    .get(30, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting the Vert.x HTTP server", error);
        } catch (ExecutionException | java.util.concurrent.TimeoutException error) {
            throw new IllegalStateException("Unable to start Vert.x HTTP server on "
                    + properties.host() + ":" + properties.port(), unwrap(error));
        }
        routesInstalled = true;
        running = true;
        LOG.info("Vert.x facade listening on {}:{}", properties.host(), server.actualPort());
    }

    /** Correlation, access log, authentication and the original public-boundary policy. */
    private void admit(RoutingContext context) {
        long started = System.nanoTime();
        String supplied = context.request().getHeader("x-request-id");
        String correlation = supplied != null && CORRELATION.matcher(supplied).matches()
                ? supplied : UUID.randomUUID().toString();
        context.request().headers().set("x-request-id", correlation);
        String template = RouteTemplates.templateOf(context.request().path());
        String method = context.request().method().name();
        HttpServerResponse response = context.response();
        response.putHeader("x-request-id", correlation);
        AtomicBoolean logged = new AtomicBoolean();
        Runnable log = () -> {
            if (logged.compareAndSet(false, true)) {
                // Never the concrete path, query, bodies, credentials or model context.
                ACCESS.info("correlation={} method={} route={} status={} durationMs={} outcome={}",
                        correlation, method, template, response.getStatusCode(),
                        (System.nanoTime() - started) / 1_000_000L,
                        response.ended() ? "complete" : "disconnected");
            }
        };
        response.endHandler(ignored -> log.run());
        // The answer went out before a request body was fully relayed (an early refusal, or a
        // bounded upload). Release the private request, then drain and discard the rest of the
        // public body for a bounded time before closing: closing a socket with unread input makes
        // the kernel send a reset that can destroy the answer the client has not read yet (the
        // source's Node server drains too). Bodyless requests keep their keep-alive connection.
        // An answer that starts before the body was fully relayed must tell the client not to
        // reuse this connection: it is closed after the bounded drain below.
        response.headersEndHandler(ignored -> {
            if (!context.request().isEnded() && !PublicRequestTranslator.bodyFullyRelayed(context)) {
                response.putHeader("connection", "close");
            }
        });
        response.bodyEndHandler(ignored -> {
            if (!context.request().isEnded() && !PublicRequestTranslator.bodyFullyRelayed(context)) {
                PublicRequestTranslator.abandonBody(context);
                lingerThenClose(context.request());
            }
        });
        response.closeHandler(ignored -> log.run());
        context.put(ACCESS_LOG, log);

        Optional<PublicAccessPolicy.Refusal> refusal = accessPolicy.check(context.request());
        if (refusal.isPresent()) {
            response.putHeader("cache-control", "no-store");
            json(response, refusal.get().status(), new JsonObject().put("error", refusal.get().message()).encode());
            return;
        }
        if (!accessPolicy.gatewayCaller(context.request())) {
            // Only Kong's generated scheme is trusted; never pass a renderer-supplied one on.
            context.request().headers().remove("x-forwarded-proto");
        }
        context.next();
    }

    private void dispatch(RoutingContext context) {
        if (context.request().path().equals(TWIN_ROUTE)) {
            twinSummary(context);
        } else {
            forward(context);
        }
    }

    private void twinSummary(RoutingContext context) {
        HttpServerResponse response = context.response();
        if (context.request().method() != io.vertx.core.http.HttpMethod.GET) {
            response.putHeader("allow", "GET");
            json(response, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        response.putHeader("cache-control", "no-store");
        facade.twinSummary().whenComplete((summary, error) -> {
            if (response.closed() || response.ended()) {
                return;
            }
            if (error == null) {
                json(response, 200, toJson(summary));
                return;
            }
            Throwable cause = unwrap(error);
            PeerFailure.Kind kind = cause instanceof PeerFailure failure ? failure.kind() : null;
            if (kind == PeerFailure.Kind.NOT_FOUND) {
                json(response, 404, "{\"code\":\"twin_missing\"}");
            } else if (kind == PeerFailure.Kind.UNAVAILABLE || kind == PeerFailure.Kind.DEADLINE_EXCEEDED) {
                json(response, 503, "{\"code\":\"twin_unavailable\"}");
            } else {
                LOG.warn("Twin summary failed: {}", cause.toString());
                json(response, 502, "{\"code\":\"twin_invalid_response\"}");
            }
        });
    }

    private void forward(RoutingContext context) {
        HttpServerResponse response = context.response();
        HttpServerRequest request = context.request();
        Runnable accessLog = context.get(ACCESS_LOG);
        Optional<UploadLimits.Limit> limit = UploadLimits.forTemplate(RouteTemplates.templateOf(request.path()));
        AtomicReference<CompletableFuture<FacadeResponse>> exchange = new AtomicReference<>();
        // The body crossed the source limit: NARU gets a grace period to give the source's own
        // answer; if it stays silent, abandon the private request and refuse as the source does.
        Runnable onOverflow = () -> limit.ifPresent(bound -> vertx.setTimer(uploadGraceMillis, ignored -> {
            CompletableFuture<FacadeResponse> pending = exchange.get();
            if (pending != null && pending.cancel(false)) {
                refuseOversized(response, bound);
            }
        }));
        try {
            FacadeRequest translated = limit.isPresent()
                    ? requestTranslator.translate(context, limit.get().maxBytes(), onOverflow)
                    : requestTranslator.translate(context);
            CompletableFuture<FacadeResponse> pending = facade.forward(translated).toCompletableFuture();
            exchange.set(pending);
            // Until peer headers arrive, a departing caller cancels the exchange; afterwards the
            // response writer installs its own close handler that cancels the body.
            response.closeHandler(ignored -> {
                pending.cancel(false);
                if (accessLog != null) {
                    accessLog.run();
                }
            });
            pending.whenComplete((result, error) -> {
                if (error instanceof CancellationException) {
                    return;
                }
                if (error != null) {
                    writeNaruFailure(response, unwrap(error));
                } else {
                    responseWriter.write(response, result, accessLog);
                }
            });
        } catch (RuntimeException error) {
            writeNaruFailure(response, error);
        }
    }

    private void lingerThenClose(HttpServerRequest request) {
        long timer = vertx.setTimer(LINGER_MILLIS, ignored -> request.connection().close());
        request.exceptionHandler(ignored -> { });
        request.handler(ignored -> { });
        request.endHandler(ignored -> {
            vertx.cancelTimer(timer);
            request.connection().close();
        });
        request.resume();
    }

    private static void refuseOversized(HttpServerResponse response, UploadLimits.Limit bound) {
        if (response.closed() || response.ended() || response.headWritten()) {
            return;
        }
        bound.headers().forEach(response::putHeader);
        json(response, bound.status(), bound.refusal());
    }

    /**
     * Before headers: an unreachable NARU facade is a clear 503. After headers the status cannot
     * change, so the connection is reset and the renderer's bounded recovery takes over.
     */
    private static void writeNaruFailure(HttpServerResponse response, Throwable error) {
        if (response.closed() || response.ended()) {
            return;
        }
        if (response.headWritten()) {
            response.reset();
            return;
        }
        response.putHeader("cache-control", "no-store");
        if (error instanceof PeerFailure failure
                && (failure.kind() == PeerFailure.Kind.UNAVAILABLE
                        || failure.kind() == PeerFailure.Kind.DEADLINE_EXCEEDED)) {
            json(response, 503, "{\"error\":\"The learning service is unavailable.\",\"code\":\"naru_unavailable\"}");
        } else {
            LOG.warn("NARU exchange failed: {}", error.toString());
            json(response, 502, "{\"error\":\"The learning service failed.\",\"code\":\"naru_bad_gateway\"}");
        }
    }

    private static void json(HttpServerResponse response, int status, String body) {
        response.setStatusCode(status)
                .putHeader("content-type", "application/json")
                .end(body);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String toJson(ProfileSummary summary) {
        return new JsonObject()
                .put("profileId", summary.profileId())
                .put("sequence", summary.sequence())
                .put("teachingSessions", summary.teachingSessions())
                .put("practiceSessions", summary.practiceSessions())
                .put("propositions", summary.propositions())
                .put("reasoningChains", summary.reasoningChains())
                .encode();
    }

    /** Actual bound port (useful when configured with an ephemeral port in tests/launchers). */
    public int actualPort() {
        HttpServer current = server;
        return current == null ? -1 : current.actualPort();
    }

    @Override
    public void stop() {
        HttpServer current = server;
        running = false;
        routesInstalled = false;
        server = null;
        if (current != null) {
            current.close().toCompletionStage().toCompletableFuture().join();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
