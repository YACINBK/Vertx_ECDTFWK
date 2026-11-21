package org.naruprof.vertx.adapter;

import io.vertx.core.AsyncResult;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.ext.web.Router;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

@Component
public final class VertxHttpServer implements SmartLifecycle {
    private final Vertx vertx;
    private final VertxProperties properties;
    private final PublicApplicationFacade facade;
    private final PublicRequestTranslator requestTranslator;
    private final PublicResponseWriter responseWriter;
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
    }

    @Override
    public void start() {
        if (running) {
            return;
        }
        Router router = Router.router(vertx);
        router.get("/internal/health/live").handler(context ->
                context.response().setStatusCode(200).end("{\"status\":\"live\"}"));
        router.get("/internal/health/ready").handler(context -> {
            if (routesInstalled) {
                context.response().setStatusCode(200).end("{\"status\":\"ready\"}");
            } else {
                context.response().setStatusCode(503).end("{\"status\":\"starting\"}");
            }
        });
        router.get("/demo").handler(context -> context.response()
                .putHeader("content-type", "text/html; charset=utf-8")
                .setStatusCode(200)
                .end(DemoPage.content()));
        router.get("/api/naruprof/twin/summary").handler(context ->
                facade.twinSummary().whenComplete((summary, error) -> {
                    if (error != null) {
                        writeFailure(context, unwrap(error));
                    } else {
                        context.response()
                                .putHeader("content-type", "application/json")
                                .setStatusCode(200)
                                .end(toJson(summary));
                    }
                }));
        router.get("/api/jobs").handler(context -> {
            String chatId = context.request().getParam("chatId");
            if (chatId == null || chatId.isBlank()) {
                context.response().setStatusCode(400)
                        .putHeader("content-type", "application/json")
                        .end("{\"error\":\"chatId query parameter is required\"}");
                return;
            }
            if (!chatId.matches("[A-Za-z0-9_-]+")) {
                context.response().setStatusCode(400)
                        .putHeader("content-type", "application/json")
                        .end("{\"error\":\"Invalid chatId\"}");
                return;
            }
            forward(context);
        });
        router.route("/api/jobs").handler(context ->
                context.response().setStatusCode(405)
                        .putHeader("allow", "GET")
                        .end());
        router.get("/api/chats/:id/stream").handler(this::forward);
        router.route("/api/*").handler(context -> {
            forward(context);
        });

        Promise<HttpServer> started = Promise.promise();
        vertx.createHttpServer(new HttpServerOptions().setHost(properties.host()))
                .requestHandler(router)
                .listen(properties.port(), started);
        started.future().onComplete(this::completeStart);
    }

    private void forward(io.vertx.ext.web.RoutingContext context) {
        try {
            facade.forward(requestTranslator.translate(context))
                    .whenComplete((response, error) -> {
                        if (error != null) {
                            writeFailure(context, unwrap(error));
                        } else {
                            responseWriter.write(context.response(), response);
                        }
                    });
        } catch (RuntimeException error) {
            writeFailure(context, error);
        }
    }

    private static void writeFailure(io.vertx.ext.web.RoutingContext context, Throwable error) {
        if (error instanceof PeerFailure failure) {
            int status = switch (failure.kind()) {
                case NOT_FOUND -> 404;
                case UNAVAILABLE -> 503;
                default -> 502;
            };
            context.response().setStatusCode(status).end(errorBody(failure));
            return;
        }
        context.response().setStatusCode(502).end("{\"code\":\"peer_failure\"}");
    }

    private static Throwable unwrap(Throwable error) {
        if ((error instanceof java.util.concurrent.CompletionException
                || error instanceof java.util.concurrent.ExecutionException)
                && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private static String errorBody(PeerFailure failure) {
        return switch (failure.kind()) {
            case NOT_FOUND -> "{\"code\":\"twin_missing\"}";
            case UNAVAILABLE -> "{\"code\":\"twin_unavailable\"}";
            default -> "{\"code\":\"twin_invalid_response\"}";
        };
    }

    private static String toJson(ProfileSummary summary) {
        return new io.vertx.core.json.JsonObject()
                .put("profileId", summary.profileId())
                .put("sequence", summary.sequence())
                .put("teachingSessions", summary.teachingSessions())
                .put("practiceSessions", summary.practiceSessions())
                .put("propositions", summary.propositions())
                .put("reasoningChains", summary.reasoningChains())
                .encode();
    }

    private void completeStart(AsyncResult<HttpServer> result) {
        if (result.succeeded()) {
            server = result.result();
            routesInstalled = true;
            running = true;
            return;
        }
        throw new IllegalStateException("Unable to start Vert.x HTTP server", result.cause());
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
