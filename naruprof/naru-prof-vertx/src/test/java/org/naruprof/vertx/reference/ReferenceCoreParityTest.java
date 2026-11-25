package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Phase 1 exit: core routes through Vert.x behave exactly like the original LearnHarness.
 *
 * <p>Two identical, fresh baseline servers: one called directly ("direct"), one behind the
 * Vert.x facade ("vertx"). The same scripted calls run against both and every answer (status,
 * media type, normalised body) must match. The Vert.x transcript is also the golden file.
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReferenceCoreParityTest {
    private static final Path GOLDEN = Path.of("src", "test", "resources", "golden", "core-scenario.json");

    private Vertx vertx;
    private ScriptedModel directModel;
    private ScriptedModel vertxModel;
    private ReferencePeer directPeer;
    private ReferencePeer vertxPeer;
    private VertxHttpServer facade;
    private HttpTarget direct;
    private HttpTarget throughVertx;

    @BeforeAll
    void start() {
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

    @AfterAll
    void stop() {
        if (facade != null) {
            facade.stop();
        }
        if (directModel != null) {
            directModel.close();
            vertxModel.close();
        }
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().join();
        }
        if (directPeer != null) {
            directPeer.close();
        }
        if (vertxPeer != null) {
            vertxPeer.close();
        }
    }

    // ------------------------------------------------------------------ scenario

    private record Step(String label, BiFunction<HttpTarget, Map<String, String>, HttpTarget.Reply> call) {
    }

    private List<Step> coreScenario(Map<HttpTarget, ScriptedModel> models) {
        String missing = "chat_0_0";
        return List.of(
                new Step("GET /api/settings", (t, c) -> t.call(HttpMethod.GET, "/api/settings", null)),
                new Step("GET /api/chats (empty)", (t, c) -> t.call(HttpMethod.GET, "/api/chats", null)),
                new Step("POST /api/chats", (t, c) -> remember(c, "chat",
                        t.call(HttpMethod.POST, "/api/chats", "{\"title\":\"Fractions\"}"))),
                new Step("GET /api/chats/[id]", (t, c) -> t.call(HttpMethod.GET, "/api/chats/" + c.get("chat"), null)),
                new Step("PUT /api/chats/[id] rename", (t, c) -> t.call(HttpMethod.PUT, "/api/chats/" + c.get("chat"),
                        "{\"title\":\"Equivalent fractions\"}")),
                new Step("PUT /api/chats/[id] blank title 400", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/chats/" + c.get("chat"), "{\"title\":\"  \"}")),
                new Step("GET /api/chats/[id] unknown 404", (t, c) -> t.call(HttpMethod.GET, "/api/chats/" + missing, null)),
                new Step("PATCH /api/chats undeclared method", (t, c) -> t.call(HttpMethod.PATCH, "/api/chats", "{}")),
                new Step("POST /api/chat models missing 503", (t, c) -> t.call(HttpMethod.POST, "/api/chat",
                        admission(c.get("chat"), "Why is 1/2 equal to 2/4?"))),
                new Step("GET /api/chats/[id]/stream idle", (t, c) -> t.call(HttpMethod.GET,
                        "/api/chats/" + c.get("chat") + "/stream", null)),
                new Step("POST /api/activity/abort invalid 400", (t, c) -> t.call(HttpMethod.POST, "/api/activity/abort", "{}")),
                new Step("POST /api/activity/abort idle turn 409", (t, c) -> t.call(HttpMethod.POST, "/api/activity/abort",
                        "{\"kind\":\"turn\",\"id\":\"" + c.get("chat") + "\"}")),
                new Step("GET /api/jobs", (t, c) -> t.call(HttpMethod.GET, "/api/jobs?chatId=" + c.get("chat"), null)),
                new Step("GET /api/jobs invalid 400", (t, c) -> t.call(HttpMethod.GET, "/api/jobs?chatId=bad%2Fid", null)),
                new Step("POST /api/custom-provider cross-origin 403", (t, c) -> t.call(HttpMethod.POST,
                        "/api/custom-provider", "{}", "Origin", "http://127.0.0.1:1")),
                new Step("GET /api/custom-provider", (t, c) -> remember(c, "etag",
                        t.call(HttpMethod.GET, "/api/custom-provider", null))),
                new Step("POST /api/custom-provider connect", (t, c) -> t.call(HttpMethod.POST, "/api/custom-provider",
                        new JsonObject().put("baseUrl", models.get(t).baseUrl()).put("authMode", "keyless").encode(),
                        "Origin", t.origin(), "Sec-Fetch-Site", "same-origin", "If-Match", c.get("etag"))),
                new Step("PUT /api/settings/models", (t, c) -> t.call(HttpMethod.PUT, "/api/settings/models",
                        modelsSection(), "Origin", t.origin())),
                new Step("GET /api/models", (t, c) -> t.call(HttpMethod.GET, "/api/models", null)),
                new Step("DELETE /api/chats/[id] without mode 400", (t, c) -> t.call(HttpMethod.DELETE,
                        "/api/chats/" + c.get("chat"), null)),
                new Step("DELETE /api/chats/[id]?mode=preserve-graph", (t, c) -> t.call(HttpMethod.DELETE,
                        "/api/chats/" + c.get("chat") + "?mode=preserve-graph", null)),
                new Step("GET /api/chats/[id] after delete 404", (t, c) -> t.call(HttpMethod.GET,
                        "/api/chats/" + c.get("chat"), null)));
    }

    @Test
    @Order(1)
    void coreScenarioThroughVertxMatchesTheBaselineCalledDirectly() throws IOException {
        Map<HttpTarget, ScriptedModel> models = Map.of(direct, directModel, throughVertx, vertxModel);
        Map<String, String> directContext = new HashMap<>();
        Map<String, String> vertxContext = new HashMap<>();
        List<JsonObject> transcript = new ArrayList<>();
        List<String> mismatches = new ArrayList<>();

        for (Step step : coreScenario(models)) {
            JsonObject expected = record(step.label(), step.call().apply(direct, directContext));
            JsonObject actual = record(step.label(), step.call().apply(throughVertx, vertxContext));
            transcript.add(actual);
            if (!expected.equals(actual)) {
                mismatches.add(step.label() + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
            }
        }

        assertThat(mismatches).as("Vert.x must not change any core-route answer").isEmpty();
        assertGolden(transcript);
    }

    /** Live turn on the real baseline: admission, overlap, partial before settlement, single settlement. */
    @Test
    @Order(2)
    void liveTurnThroughVertxAdmitsStreamsPartialAndSettlesOnce() {
        String chat = id(throughVertx.call(HttpMethod.POST, "/api/chats", "{\"title\":\"Live\"}"));
        ScriptedModel.Turn turn = vertxModel.script(List.of("Halving ", "both "), List.of("parts keeps the ratio."));

        HttpTarget.Reply admitted = throughVertx.call(HttpMethod.POST, "/api/chat", admission(chat, "Why?"));
        assertThat(admitted.status()).as(admitted.body()).isEqualTo(200);
        assertThat(new JsonObject(admitted.body()).getBoolean("ok")).isTrue();

        HttpTarget.Reply overlap = throughVertx.call(HttpMethod.POST, "/api/chat", admission(chat, "Again"));
        assertThat(overlap.status()).as(overlap.body()).isEqualTo(409);

        HttpTarget.Stream stream = throughVertx.open("/api/chats/" + chat + "/stream");
        HttpTarget.await(() -> stream.text().contains("both"), 20);
        assertThat(stream.ended()).as("partial must arrive before settlement").isFalse();
        assertThat(Normalizer.mediaType(stream.contentType())).isEqualTo("text/event-stream");

        turn.release();
        HttpTarget.await(stream::ended, 20);
        assertSettledOnce(stream, "parts keeps the ratio.");
    }

    /** The original milestone, on the real original backend behind Vert.x. */
    @Test
    @Order(3)
    void twoWindowsDetachReattachAndEachShowExactlyOneSettledAnswerOnTheBaseline() {
        String chat = id(throughVertx.call(HttpMethod.POST, "/api/chats", "{\"title\":\"Two windows\"}"));
        ScriptedModel.Turn turn = vertxModel.script(List.of("Halving "), List.of("both parts keeps the ratio."));
        assertThat(throughVertx.call(HttpMethod.POST, "/api/chat", admission(chat, "Why?")).status()).isEqualTo(200);

        HttpTarget.Stream windowA = throughVertx.open("/api/chats/" + chat + "/stream");
        HttpTarget.Stream windowB = throughVertx.open("/api/chats/" + chat + "/stream");
        HttpTarget.await(() -> windowA.text().contains("Halving") && windowB.text().contains("Halving"), 20);

        windowA.disconnect();
        HttpTarget.Stream windowA2 = throughVertx.open("/api/chats/" + chat + "/stream");
        HttpTarget.await(() -> windowA2.text().contains("Halving"), 20);
        assertThat(vertxModel.abandoned()).as("a detached view must not stop the turn").isZero();

        turn.release();
        HttpTarget.await(() -> windowA2.ended() && windowB.ended(), 20);
        assertSettledOnce(windowA2, "both parts keeps the ratio.");
        assertSettledOnce(windowB, "both parts keeps the ratio.");
    }

    @Test
    @Order(4)
    void windowEventStreamDeliversNamedEventsThroughVertx() {
        // The baseline flushes /api/events headers with its first frame (an event or the 25 s
        // ping), so the status is only observable after something is announced.
        HttpTarget.Stream events = throughVertx.open("/api/events");
        String chat = id(throughVertx.call(HttpMethod.POST, "/api/chats", "{\"title\":\"Announce me\"}"));
        ScriptedModel.Turn turn = vertxModel.script(List.of("Announced."), List.of());
        assertThat(throughVertx.call(HttpMethod.POST, "/api/chat", admission(chat, "Hi")).status()).isEqualTo(200);
        HttpTarget.await(() -> events.text().contains("event: turn-started\n"), 10);
        assertThat(events.status()).isEqualTo(200);
        assertThat(Normalizer.mediaType(events.contentType())).isEqualTo("text/event-stream");
        turn.release();
        HttpTarget.await(() -> events.text().contains("event: turn-settled\n"), 20);

        assertThat(events.frames()).allMatch(frame -> frame.startsWith("event: ") || frame.startsWith(":"));
        assertThat(events.ended()).as("window event stream is long-lived").isFalse();
        events.disconnect();
    }

    // ------------------------------------------------------------------ helpers

    private static void assertSettledOnce(HttpTarget.Stream stream, String answer) {
        // A live turn ends with exactly one agent_end and the sentinel ("turn-settled" is the
        // idle-reattachment sentinel, covered by the core scenario).
        List<String> frames = stream.frames();
        assertThat(frames.stream().filter(frame -> frame.contains("\"type\":\"agent_end\"")))
                .as(stream.text()).hasSize(1);
        assertThat(frames.stream().filter(frame -> frame.equals("data: [DONE]"))).hasSize(1);
        assertThat(frames.getLast()).isEqualTo("data: [DONE]");
        assertThat(stream.text()).contains(answer);
        assertThat(stream.failed()).isFalse();
    }

    private static JsonObject record(String label, HttpTarget.Reply reply) {
        return new JsonObject()
                .put("step", label)
                .put("status", reply.status())
                .put("mediaType", Normalizer.mediaType(reply.contentType()))
                .put("body", Normalizer.normalize(reply.body()));
    }

    private static HttpTarget.Reply remember(Map<String, String> context, String key, HttpTarget.Reply reply) {
        if (key.equals("etag")) {
            context.put(key, reply.etag());
        } else if (reply.status() == 200) {
            context.put(key, new JsonObject(reply.body()).getString("id"));
        }
        return reply;
    }

    private static String id(HttpTarget.Reply reply) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return new JsonObject(reply.body()).getString("id");
    }

    private static String admission(String chatId, String text) {
        return new JsonObject().put("chatId", chatId)
                .put("input", new JsonObject().put("type", "text").put("text", text)).encode();
    }

    private static String modelsSection() {
        JsonObject model = new JsonObject().put("model",
                new JsonObject().put("provider", "custom").put("id", ScriptedModel.MODEL_ID));
        return new JsonObject().put("strong", model).put("cheap", model.copy()).put("vision", model.copy()).encode();
    }

    /** Compares with the committed golden transcript; {@code -Dgolden.update=true} rewrites it. */
    private static void assertGolden(List<JsonObject> transcript) throws IOException {
        String rendered = new io.vertx.core.json.JsonArray(transcript).encodePrettily() + "\n";
        Path generated = Path.of("target", "golden", GOLDEN.getFileName().toString());
        Files.createDirectories(generated.getParent());
        Files.writeString(generated, rendered, StandardCharsets.UTF_8);
        if (Boolean.getBoolean("golden.update") || !Files.exists(GOLDEN)) {
            Files.createDirectories(GOLDEN.getParent());
            Files.writeString(GOLDEN, rendered, StandardCharsets.UTF_8);
            return;
        }
        assertThat(rendered).as("golden transcript " + GOLDEN + " (rerun with -Dgolden.update=true if the baseline changed)")
                .isEqualTo(Files.readString(GOLDEN, StandardCharsets.UTF_8));
    }
}
