package org.naruprof.vertx.adapter;

import io.vertx.core.MultiMap;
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

/**
 * Public Vert.x Web adapter. It authenticates the hop and enforces the original public-boundary
 * policy, then relays every {@code /api} request to NARU unchanged. It makes no application
 * decision: admission, validation, method refusal and canonical outcomes belong to NARU. The one
 * Vert.x-owned route is the additional read-only twin summary.
 */
public final class VertxHttpServer {
    private static final Logger ACCESS = LoggerFactory.getLogger("naruprof.vertx.access");
    private static final Logger LOG = LoggerFactory.getLogger(VertxHttpServer.class);
    private static final Pattern CORRELATION = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String TWIN_ROUTE = "/api/naruprof/twin/summary";
    private static final String ACCESS_LOG = "naruprof.accessLog";
    /**
     * Routes with no response-header deadline (approved 2026-11-25): streams, and finite routes the
     * source lets run long (PDF/notes import, document conversion, plugin calls, model discovery,
     * extraction start). Every other /api route waits at most naru-header-deadline for NARU.
     */
    static final java.util.Set<String> LONG_ROUTES = java.util.Set.of(
            "/api/events", "/api/chats/[id]/stream", "/api/chat",
            "/api/chats/[id]/side-chats", "/api/chats/[id]/side-chats/[threadId]", "/api/chats/[id]/steer",
            "/api/graph/import", "/api/plugins/[id]/documents/markdown", "/api/plugins/[id]/call",
            "/api/custom-provider", "/api/graph/coverage/extract");
    /** Bound for draining an unread public body after an early answer (cf. nginx lingering_timeout). */
    private static final long LINGER_MILLIS = 5_000;

    private final Vertx vertx;
    private final VertxProperties properties;
    private final PublicApplicationFacade facade;
    private final PublicRequestTranslator requestTranslator;
    private final PublicResponseWriter responseWriter;
    private final PublicAccessPolicy accessPolicy;
    private final long uploadGraceMillis;
    private final long headerDeadlineMillis;
    private final long shutdownGraceMillis;
    /** Finite /api exchanges still in progress (streams stop counting once their headers go out). */
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean draining;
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
        this.headerDeadlineMillis = properties.peers().naruHeaderDeadline().toMillis();
        this.shutdownGraceMillis = properties.peers().shutdownGrace().toMillis();
    }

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
        // Graceful shutdown accounting: one decrement per exchange (end, close, or once it turns out
        // to be a stream, which is never waited for).
        AtomicBoolean settled = new AtomicBoolean();
        Runnable release = () -> {
            if (settled.compareAndSet(false, true)) {
                inFlight.decrementAndGet();
            }
        };
        inFlight.incrementAndGet();
        response.endHandler(ignored -> {
            release.run();
            log.run();
        });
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
            String type = response.headers().get("content-type");
            if (type != null && (type.startsWith("text/event-stream") || type.startsWith("application/x-ndjson"))) {
                release.run(); // long-lived: shutdown does not wait for it
            }
        });
        response.bodyEndHandler(ignored -> {
            if (!context.request().isEnded() && !PublicRequestTranslator.bodyFullyRelayed(context)) {
                PublicRequestTranslator.abandonBody(context);
                lingerThenClose(context.request());
            }
        });
        response.closeHandler(ignored -> {
            release.run();
            log.run();
        });
        context.put(ACCESS_LOG, (Runnable) () -> {
            release.run();
            log.run();
        });

        if (draining) {
            response.putHeader("cache-control", "no-store").putHeader("connection", "close");
            json(response, 503, "{\"error\":\"The application is shutting down.\",\"code\":\"facade_shutting_down\"}");
            return;
        }

        Optional<PublicAccessPolicy.Refusal> refusal = accessPolicy.check(context.request());
        if (refusal.isPresent()) {
            response.putHeader("cache-control", "no-store");
            json(response, refusal.get().status(), new JsonObject().put("error", refusal.get().message()).encode());
            return;
        }
        if (!accessPolicy.gatewayCaller(context.request())) {
            // Contract: "Vert.x reconstructs the public browser context only for the trusted Kong
            // caller." A server-rendered read carries no browser context, so none of it is passed on:
            // not Kong's scheme, not Origin / Sec-Fetch-*, not the x-learnharness-* markers.
            MultiMap headers = context.request().headers();
            headers.names().stream()
                    .filter(name -> {
                        String lower = name.toLowerCase(java.util.Locale.ROOT);
                        return lower.equals("x-forwarded-proto") || lower.equals("origin")
                                || lower.startsWith("sec-fetch-") || lower.startsWith("x-learnharness-");
                    })
                    .toList()
                    .forEach(headers::remove);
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
            if (!LONG_ROUTES.contains(RouteTemplates.templateOf(request.path()))) {
                long timer = vertx.setTimer(headerDeadlineMillis, ignored -> {
                    if (pending.cancel(false)) {
                        writeNaruFailure(response, new PeerFailure(PeerFailure.Kind.DEADLINE_EXCEEDED,
                                "NARU did not answer within the header deadline"));
                    }
                });
                pending.whenComplete((ignored, error) -> vertx.cancelTimer(timer));
            }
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
                    if (accessLog != null && !response.ended()) {
                        accessLog.run(); // a reset after headers fires no end/close handler
                    }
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

    /**
     * Graceful shutdown (approved 2026-11-25): readiness turns 503 at once, new /api requests get
     * 503 with Connection: close, finite requests in progress may finish within shutdown-grace,
     * then the listener closes, which resets the remaining streams so clients reconnect.
     */
    public void stop() {
        HttpServer current = server;
        draining = true;
        routesInstalled = false;
        if (current != null) {
            long deadline = System.nanoTime() + shutdownGraceMillis * 1_000_000L;
            while (inFlight.get() > 0 && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (inFlight.get() > 0) {
                LOG.warn("Shutdown grace elapsed with {} request(s) still in progress", inFlight.get());
            }
        }
        running = false;
        server = null;
        if (current != null) {
            current.close().toCompletionStage().toCompletableFuture().join();
        }
    }

    public boolean isRunning() {
        return running;
    }
}
