package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Two identical fresh baselines, each with its own scripted model: one called directly, one
 * behind the real Vert.x facade. A test performs the same steps on {@link #direct()} and
 * {@link #vertx()} and compares the answers.
 */
final class ReferenceStack implements AutoCloseable {
    private final Vertx vertx;
    private final ReferencePeer directPeer;
    private final ReferencePeer vertxPeer;
    private final ScriptedModel directModel;
    private final ScriptedModel vertxModel;
    private final VertxHttpServer facade;
    private final HttpTarget direct;
    private final HttpTarget throughVertx;

    private ReferenceStack() {
        directPeer = ReferencePeer.start();
        vertxPeer = ReferencePeer.start();
        vertx = Vertx.vertx();
        directModel = new ScriptedModel(vertx);
        vertxModel = new ScriptedModel(vertx);
        VertxProperties properties = TestProperties.of(0, vertxPeer.uri(), URI.create("http://127.0.0.1:1"), "profile-1");
        facade = new VertxHttpServer(vertx, properties,
                new DefaultPublicApplicationFacade(
                        new VertxRuntimeConfiguration().naruFacade(vertx, properties),
                        () -> CompletableFuture.failedFuture(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "none"))),
                new PublicRequestTranslator(), new PublicResponseWriter());
        facade.start();
        HttpClient client = vertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(32));
        direct = new HttpTarget("direct", client, directPeer.port(), Map.of());
        throughVertx = new HttpTarget("vertx", client, facade.actualPort(),
                Map.of("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN));
    }

    static ReferenceStack start() {
        return new ReferenceStack();
    }

    HttpTarget direct() {
        return direct;
    }

    HttpTarget vertx() {
        return throughVertx;
    }

    ScriptedModel model(HttpTarget target) {
        return target == direct ? directModel : vertxModel;
    }

    /** Connects the scripted model as the custom provider and selects it for every slot. */
    void configureModel(HttpTarget target) {
        HttpTarget.Reply current = target.call(HttpMethod.GET, "/api/custom-provider", null);
        HttpTarget.Reply connect = target.call(HttpMethod.POST, "/api/custom-provider",
                new JsonObject().put("baseUrl", model(target).baseUrl()).put("authMode", "keyless").encode(),
                "Origin", target.origin(), "Sec-Fetch-Site", "same-origin", "If-Match", current.etag());
        assertThat(connect.status()).as(connect.body()).isEqualTo(200);
        JsonObject slot = new JsonObject().put("model",
                new JsonObject().put("provider", "custom").put("id", ScriptedModel.MODEL_ID));
        HttpTarget.Reply models = target.call(HttpMethod.PUT, "/api/settings/models",
                new JsonObject().put("strong", slot).put("cheap", slot.copy()).put("vision", slot.copy()).encode(),
                "Origin", target.origin());
        assertThat(models.status()).as(models.body()).isEqualTo(200);
    }

    static String admission(String chatId, String text) {
        return new JsonObject().put("chatId", chatId)
                .put("input", new JsonObject().put("type", "text").put("text", text)).encode();
    }

    static String id(HttpTarget.Reply reply) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return new JsonObject(reply.body()).getString("id");
    }

    static JsonObject record(String label, HttpTarget.Reply reply) {
        return new JsonObject()
                .put("step", label)
                .put("status", reply.status())
                .put("mediaType", Normalizer.mediaType(reply.contentType()))
                .put("body", Normalizer.normalize(reply.body()));
    }

    /**
     * Compares with the committed golden file {@code src/test/resources/golden/<name>};
     * {@code -Dgolden.update=true} (or a missing file) writes it.
     */
    static void assertGolden(String name, JsonArray transcript) {
        java.nio.file.Path golden = java.nio.file.Path.of("src", "test", "resources", "golden", name);
        String rendered = transcript.encodePrettily() + "\n";
        try {
            if (Boolean.getBoolean("golden.update") || !java.nio.file.Files.exists(golden)) {
                java.nio.file.Files.createDirectories(golden.getParent());
                java.nio.file.Files.writeString(golden, rendered, java.nio.charset.StandardCharsets.UTF_8);
                return;
            }
            assertThat(rendered).as("golden " + golden + " (rerun with -Dgolden.update=true if the baseline changed)")
                    .isEqualTo(java.nio.file.Files.readString(golden, java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    @Override
    public void close() {
        facade.stop();
        directModel.close();
        vertxModel.close();
        vertx.close().toCompletionStage().toCompletableFuture().join();
        directPeer.close();
        vertxPeer.close();
    }
}
