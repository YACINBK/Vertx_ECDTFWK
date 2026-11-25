package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.naruprof.vertx.reference.ReferenceStack.admission;
import static org.naruprof.vertx.reference.ReferenceStack.id;

import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Phase 2, group 3: binary and asset routes on the baseline, directly and through Vert.x: the
 * image-snapshot route's refusals, the Markdown export of a real lesson (attachment filename
 * from a Unicode title) and plugin assets (real binary files, catch-all segments, escaped
 * traversal attempts, HEAD). Bodies are compared byte for byte.
 *
 * <p>Open: the snapshot <em>success</em> path. Snapshots are minted only by the teacher-phase
 * {@code show_image} tool (the opening turn's agent does not have it), so it needs a scripted
 * multi-turn lesson; the success body is JSON on the same generic relay as other JSON routes.
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReferenceBinaryRoutesTest {
    private static final String TITLE = "Équivalent fractions: ½ = 2/4";

    private ReferenceStack stack;
    private final Map<HttpTarget, Lesson> lessons = new HashMap<>();

    private record Lesson(String chatId, String snapshotId) {
    }

    @BeforeAll
    void start() {
        stack = ReferenceStack.start();
        for (HttpTarget target : List.of(stack.direct(), stack.vertx())) {
            stack.configureModel(target);
            for (String plugin : List.of("coding-questions", "rich-code-blocks")) {
                HttpTarget.Reply enabled = target.call(HttpMethod.PUT, "/api/plugins/" + plugin,
                        "{\"enabled\":true}", "Origin", target.origin());
                assertThat(enabled.status()).as(enabled.body()).isEqualTo(200);
            }
            String chat = id(target.call(HttpMethod.POST, "/api/chats",
                    new JsonObject().put("title", TITLE).encode()));
            stack.model(target).scriptFor("Why is one half two quarters?",
                    List.of("Because ", "½ = 2/4 — “both” name one ratio. "), List.of()).release();
            assertThat(target.call(HttpMethod.POST, "/api/chat",
                    admission(chat, "Why is one half two quarters?")).status()).isEqualTo(200);
            HttpTarget.Stream turn = target.open("/api/chats/" + chat + "/stream");
            HttpTarget.await(turn::ended, 30);
            lessons.put(target, new Lesson(chat, "f".repeat(64)));
        }
    }

    @AfterAll
    void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    private record Step(String label, BiFunction<HttpTarget, Lesson, HttpTarget.RawReply> call) {
    }

    @Test
    void binaryAndAssetRoutesAreByteIdenticalThroughVertx() throws IOException {
        String zeros = "0".repeat(64);
        List<Step> steps = List.of(
                new Step("GET image snapshot not stored 404", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/" + l.chatId() + "/images/" + l.snapshotId())),
                new Step("GET image malformed id 404", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/" + l.chatId() + "/images/abc")),
                new Step("GET image unknown snapshot 404", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/" + l.chatId() + "/images/" + zeros)),
                new Step("GET image unknown chat 404", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/chat_0_0/images/" + l.snapshotId())),
                new Step("GET markdown export", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/" + l.chatId() + "/markdown")),
                new Step("GET markdown unknown chat 404", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/chats/chat_0_0/markdown")),
                new Step("GET asset nested", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/rich-code-blocks/assets/assets/tex-worker.js")),
                new Step("GET asset main.js", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/coding-questions/assets/main.js")),
                new Step("GET asset styles.css", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/coding-questions/assets/styles.css")),
                new Step("HEAD asset", (t, l) -> t.callRaw(HttpMethod.HEAD,
                        "/api/plugins/rich-code-blocks/assets/assets/tex-worker.js")),
                new Step("GET asset missing file", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/coding-questions/assets/missing.js")),
                new Step("GET asset unknown plugin", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/no-such-plugin/assets/main.js")),
                new Step("GET asset encoded slash in a segment", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/rich-code-blocks/assets/assets%2Ftex-worker.js")),
                new Step("GET asset escaped traversal", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/coding-questions/assets/%2E%2E/%2E%2E/package.json")),
                new Step("GET asset encoded traversal in a segment", (t, l) -> t.callRaw(HttpMethod.GET,
                        "/api/plugins/coding-questions/assets/..%2F..%2Fpackage.json")));

        List<String> mismatches = new ArrayList<>();
        JsonArray transcript = new JsonArray();
        for (Step step : steps) {
            JsonObject expected = describe(step.label(), step.call().apply(stack.direct(), lessons.get(stack.direct())));
            JsonObject actual = describe(step.label(), step.call().apply(stack.vertx(), lessons.get(stack.vertx())));
            transcript.add(portable(actual));
            if (!expected.equals(actual)) {
                mismatches.add(step.label() + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
            }
        }
        assertThat(mismatches).isEmpty();

        // Served bytes equal the file on disk (no transcoding anywhere on the path).
        Path onDisk = Path.of(".reference", "learnharness", "core-plugins", "rich-code-blocks", "assets", "tex-worker.js");
        HttpTarget.RawReply served = stack.vertx().callRaw(HttpMethod.GET,
                "/api/plugins/rich-code-blocks/assets/assets/tex-worker.js");
        assertThat(served.body()).isEqualTo(Files.readAllBytes(onDisk));

        ReferenceStack.assertGolden("binary-routes.json", transcript);
    }

    /**
     * Golden copy without build-dependent values: plugin assets are build output, so their
     * digest, size and Content-Length change with any rebuild. The per-run direct-vs-Vert.x
     * comparison above still uses the exact values.
     */
    private static JsonObject portable(JsonObject exact) {
        if (!exact.containsKey("sha256")) {
            return exact;
        }
        JsonObject copy = exact.copy().put("sha256", "<build-specific>").put("bytes", "<build-specific>");
        JsonObject headers = copy.getJsonObject("headers");
        if (headers.containsKey("content-length")) {
            headers.put("content-length", "<build-specific>");
        }
        return copy;
    }

    /** Status, framing-independent headers and a digest of the exact bytes. */
    private static JsonObject describe(String label, HttpTarget.RawReply reply) {
        Map<String, String> headers = new TreeMap<>(reply.headers());
        headers.remove("transfer-encoding"); // hop-by-hop framing, chosen per connection
        String media = Normalizer.mediaType(headers.get("content-type"));
        JsonObject result = new JsonObject()
                .put("step", label)
                .put("status", reply.status())
                .put("headers", new JsonObject(new TreeMap<>(headers)))
                .put("bytes", reply.body().length);
        if ("application/json".equals(media) || (media != null && media.startsWith("text/markdown"))) {
            // Session-specific ids/times inside text bodies are masked; everything else must match.
            result.put("body", Normalizer.normalize(new String(reply.body(), StandardCharsets.UTF_8)));
        } else {
            result.put("sha256", reply.sha256());
        }
        return result;
    }
}
