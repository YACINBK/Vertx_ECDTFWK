package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.naruprof.vertx.reference.ReferenceStack.record;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Phase 2, group 5: graph, sources, search, activity, jobs and plugin routes on the baseline,
 * directly and through Vert.x.
 *
 * <p>No model is configured, on purpose: a notes import starts a background extraction whose
 * progress would otherwise race differently on the two baselines. Without a model it settles
 * at once and identically, so every answer is comparable. Graph content produced by a real
 * extraction is integration-test territory (it needs NARU's extraction pipeline, not Vert.x).
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReferenceGraphActivityPluginsTest {
    private static final String BOUNDARY = "naruprofFixtureBoundary";

    private ReferenceStack stack;
    private final Map<HttpTarget, Map<String, String>> remembered = new HashMap<>();

    @BeforeAll
    void start() {
        stack = ReferenceStack.start();
        remembered.put(stack.direct(), new HashMap<>());
        remembered.put(stack.vertx(), new HashMap<>());
    }

    @AfterAll
    void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    private record Step(String label, BiFunction<HttpTarget, Map<String, String>, HttpTarget.Reply> call) {
    }

    @Test
    void graphActivityAndPluginRoutesAnswerIdenticallyThroughVertx() {
        List<Step> steps = List.of(
                new Step("GET /api/graph (empty)", (t, c) -> t.call(HttpMethod.GET, "/api/graph", null)),
                new Step("GET /api/graph/status", (t, c) -> t.call(HttpMethod.GET, "/api/graph/status", null)),
                new Step("GET /api/graph/costs", (t, c) -> t.call(HttpMethod.GET, "/api/graph/costs", null)),
                new Step("GET /api/graph/render-settings", (t, c) -> remember(c, "render",
                        t.call(HttpMethod.GET, "/api/graph/render-settings", null))),
                new Step("PUT /api/graph/render-settings current value", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/graph/render-settings", renderSettings(c), "Origin", t.origin())),
                new Step("PUT /api/graph/render-settings invalid JSON 400", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/graph/render-settings", "{", "Origin", t.origin())),
                new Step("PUT /api/graph/positions empty", (t, c) -> t.call(HttpMethod.PUT, "/api/graph/positions",
                        "{}", "Origin", t.origin())),
                new Step("PUT /api/graph/positions invalid JSON 400", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/graph/positions", "{", "Origin", t.origin())),
                new Step("DELETE /api/graph/nodes/[id] unknown", (t, c) -> t.call(HttpMethod.DELETE,
                        "/api/graph/nodes/node_unknown", null, "Origin", t.origin())),
                new Step("POST /api/graph/coverage/extract invalid 400", (t, c) -> t.call(HttpMethod.POST,
                        "/api/graph/coverage/extract", "{}", "Origin", t.origin())),
                new Step("POST /api/graph/coverage/extract unknown chat", (t, c) -> t.call(HttpMethod.POST,
                        "/api/graph/coverage/extract", "{\"chatId\":\"chat_0_0\"}", "Origin", t.origin())),
                new Step("GET /api/graph/sources (empty)", (t, c) -> t.call(HttpMethod.GET, "/api/graph/sources", null)),
                new Step("POST /api/graph/import notes file", (t, c) -> t.callBytes(HttpMethod.POST,
                        "/api/graph/import", "multipart/form-data; boundary=" + BOUNDARY, notes(), "Origin", t.origin())),
                new Step("GET /api/graph/sources after import", (t, c) -> remember(c, "sources",
                        t.call(HttpMethod.GET, "/api/graph/sources", null))),
                new Step("POST /api/graph/sources invalid 400", (t, c) -> t.call(HttpMethod.POST,
                        "/api/graph/sources", "{}", "Origin", t.origin())),
                new Step("GET /api/activity", (t, c) -> t.call(HttpMethod.GET, "/api/activity", null)),
                new Step("POST /api/activity/abort unknown job 404", (t, c) -> t.call(HttpMethod.POST,
                        "/api/activity/abort", "{\"kind\":\"job\",\"id\":\"job_unknown\"}", "Origin", t.origin())),
                new Step("POST /api/activity/abort invalid id 400", (t, c) -> t.call(HttpMethod.POST,
                        "/api/activity/abort", "{\"kind\":\"job\",\"id\":\"bad id!\"}", "Origin", t.origin())),
                new Step("GET /api/search", (t, c) -> t.call(HttpMethod.GET, "/api/search", null)),
                new Step("DELETE /api/graph/sources imported source", (t, c) -> t.call(HttpMethod.DELETE,
                        "/api/graph/sources", deleteFirstSource(c), "Origin", t.origin())),
                new Step("GET /api/graph/sources after delete", (t, c) -> t.call(HttpMethod.GET,
                        "/api/graph/sources", null)),
                new Step("GET /api/plugins", (t, c) -> t.call(HttpMethod.GET, "/api/plugins", null)),
                new Step("POST /api/plugins refresh invalid 400", (t, c) -> t.call(HttpMethod.POST, "/api/plugins",
                        "[]", "Origin", t.origin())),
                new Step("PUT /api/plugins/[id] invalid 400", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/plugins/flashcards", "{\"enabled\":\"yes\"}", "Origin", t.origin())),
                new Step("PUT /api/plugins/[id] unknown plugin", (t, c) -> t.call(HttpMethod.PUT,
                        "/api/plugins/no-such-plugin", "{\"enabled\":true}", "Origin", t.origin())),
                new Step("PUT /api/plugins/[id] enable", (t, c) -> t.call(HttpMethod.PUT, "/api/plugins/flashcards",
                        "{\"enabled\":true}", "Origin", t.origin())),
                new Step("POST /api/plugins/[id]/call invalid 400", (t, c) -> t.call(HttpMethod.POST,
                        "/api/plugins/flashcards/call", "[]", "Origin", t.origin())),
                new Step("POST /api/plugins/[id]/call without operation 400", (t, c) -> t.call(HttpMethod.POST,
                        "/api/plugins/flashcards/call", "{\"method\":\"no-such-method\",\"params\":{}}",
                        "Origin", t.origin())),
                new Step("OPTIONS documents/markdown", (t, c) -> t.call(HttpMethod.OPTIONS,
                        "/api/plugins/flashcards/documents/markdown", null, "Origin", t.origin())),
                new Step("GET documents/markdown refused", (t, c) -> t.call(HttpMethod.GET,
                        "/api/plugins/flashcards/documents/markdown", null)),
                new Step("PUT /api/plugins/[id] disable", (t, c) -> t.call(HttpMethod.PUT, "/api/plugins/flashcards",
                        "{\"enabled\":false}", "Origin", t.origin())));

        List<String> mismatches = new ArrayList<>();
        JsonArray transcript = new JsonArray();
        for (Step step : steps) {
            JsonObject expected = record(step.label(), step.call().apply(stack.direct(), remembered.get(stack.direct())));
            JsonObject actual = record(step.label(), step.call().apply(stack.vertx(), remembered.get(stack.vertx())));
            transcript.add(actual);
            if (!expected.equals(actual)) {
                mismatches.add(step.label() + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
            }
        }
        assertThat(mismatches).isEmpty();
        ReferenceStack.assertGolden("graph-activity-plugins.json", transcript);
    }

    private static HttpTarget.Reply remember(Map<String, String> context, String key, HttpTarget.Reply reply) {
        context.put(key, reply.body());
        return reply;
    }

    /** The stored render settings, or an empty object when the source reports {@code null}. */
    private static String renderSettings(Map<String, String> context) {
        Object decoded = io.vertx.core.json.Json.decodeValue(context.get("render"));
        if (!(decoded instanceof JsonObject current)) {
            return "{}";
        }
        Object settings = current.getValue("settings");
        return settings instanceof JsonObject object ? object.encode() : current.encode();
    }

    /** Deletes the first imported source, keeping its sessions. */
    private static String deleteFirstSource(Map<String, String> context) {
        String listing = context.get("sources");
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("\"(src_[a-f0-9]{12})\"").matcher(listing);
        assertThat(id.find()).as("an imported source in " + listing).isTrue();
        return new JsonObject().put("sourceIds", new JsonArray().add(id.group(1)))
                .put("folderIds", new JsonArray()).put("deleteSessions", false).encode();
    }

    private static Buffer notes() {
        return Buffer.buffer("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"files\"; filename=\"halves.md\""
                + "\r\nContent-Type: text/markdown\r\n\r\n# Halves\n\nOne half equals two quarters.\n\r\n--" + BOUNDARY + "--\r\n");
    }
}
