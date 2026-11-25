package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.naruprof.vertx.reference.ReferenceStack.record;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Phase 2, group 2: uploads on the real baseline at the source's exact limits, directly and
 * through Vert.x. The source refuses when bytes are strictly greater than the limit, so
 * "at limit" must reach the handler unchanged and "limit + 1" must get the source's own 413.
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReferenceUploadParityTest {
    private static final int MIB = 1024 * 1024;
    private static final int IMPORT_LIMIT = 26 * MIB;
    private static final String BOUNDARY = "naruprofFixtureBoundary";

    private ReferenceStack stack;

    @BeforeAll
    void start() {
        stack = ReferenceStack.start();
        stack.configureModel(stack.direct());
        stack.configureModel(stack.vertx());
    }

    @AfterAll
    void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    private record Step(String label, Function<HttpTarget, HttpTarget.Reply> call) {
    }

    @Test
    void uploadsAtAndAboveTheSourceLimitsAnswerIdenticallyThroughVertx() {
        List<Step> steps = List.of(
                new Step("import small notes file", t -> multipart(t, "/api/graph/import", "files", "notes.md",
                        "# Fractions\n\nEquivalent fractions name the same ratio.\n".getBytes(StandardCharsets.UTF_8))),
                new Step("import no files 400", t -> t.callBytes(HttpMethod.POST, "/api/graph/import",
                        "multipart/form-data; boundary=" + BOUNDARY, Buffer.buffer("--" + BOUNDARY + "--\r\n"))),
                new Step("import body exactly at 26 MiB (file over 25 MB) 413", t -> multipartOfTotal(t,
                        "/api/graph/import", "files", "big.md", IMPORT_LIMIT)),
                new Step("import body 26 MiB + 1 413", t -> multipartOfTotal(t,
                        "/api/graph/import", "files", "big.md", IMPORT_LIMIT + 1)),
                new Step("documents small upload", t -> multipart(t, "/api/plugins/flashcards/documents/markdown",
                        "file", "notes.md", "# Notes\n".getBytes(StandardCharsets.UTF_8))),
                new Step("documents body 26 MiB + 1", t -> multipartOfTotal(t,
                        "/api/plugins/flashcards/documents/markdown", "file", "big.md", IMPORT_LIMIT + 1)),
                new Step("subscriptions command exactly 16 KiB", t -> subscriptions(t, 16_384)),
                new Step("subscriptions command 16 KiB + 1 413", t -> subscriptions(t, 16_385)),
                new Step("custom-provider body exactly 64 KiB", t -> customProvider(t, 64 * 1024)),
                new Step("custom-provider body 64 KiB + 1 413", t -> customProvider(t, 64 * 1024 + 1)),
                new Step("graph sources body exactly 64 KiB", t -> sources(t, 64 * 1024)),
                new Step("graph sources body 64 KiB + 1 400", t -> sources(t, 64 * 1024 + 1)));

        List<String> mismatches = new ArrayList<>();
        JsonArray transcript = new JsonArray();
        for (Step step : steps) {
            JsonObject expected = record(step.label(), step.call().apply(stack.direct()));
            JsonObject actual = record(step.label(), step.call().apply(stack.vertx()));
            transcript.add(actual);
            if (!expected.equals(actual)) {
                mismatches.add(step.label() + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
            }
        }
        assertThat(mismatches).isEmpty();
        ReferenceStack.assertGolden("upload-limits.json", transcript);
    }

    // ---------------------------------------------------------------- bodies

    private static HttpTarget.Reply multipart(HttpTarget target, String uri, String field, String filename, byte[] content) {
        Buffer body = Buffer.buffer(head(field, filename)).appendBytes(content).appendString(tail());
        return target.callBytes(HttpMethod.POST, uri, "multipart/form-data; boundary=" + BOUNDARY, body,
                "Origin", target.origin());
    }

    /** A one-file multipart body whose total size is exactly {@code total} bytes. */
    private static HttpTarget.Reply multipartOfTotal(HttpTarget target, String uri, String field, String filename,
                                                     int total) {
        int overhead = head(field, filename).getBytes(StandardCharsets.UTF_8).length + tail().length();
        byte[] content = new byte[total - overhead];
        java.util.Arrays.fill(content, (byte) 'a');
        Buffer body = Buffer.buffer(head(field, filename)).appendBytes(content).appendString(tail());
        assertThat(body.length()).isEqualTo(total);
        return target.callBytes(HttpMethod.POST, uri, "multipart/form-data; boundary=" + BOUNDARY, body,
                "Origin", target.origin());
    }

    private static String head(String field, String filename) {
        return "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: text/markdown\r\n\r\n";
    }

    private static String tail() {
        return "\r\n--" + BOUNDARY + "--\r\n";
    }

    /** A JSON object padded to exactly {@code size} bytes. */
    private static Buffer paddedJson(int size, String prefix) {
        String open = "{" + prefix + "\"pad\":\"";
        String close = "\"}";
        return Buffer.buffer(open + "x".repeat(size - open.length() - close.length()) + close);
    }

    private static HttpTarget.Reply subscriptions(HttpTarget target, int size) {
        Buffer body = paddedJson(size, "\"providerId\":\"chatgpt\",\"op\":\"status\",");
        assertThat(body.length()).isEqualTo(size);
        return target.callBytes(HttpMethod.POST, "/api/subscriptions", "application/json", body,
                "Origin", target.origin(), "Sec-Fetch-Site", "same-origin", "x-learnharness-subscriptions", "1");
    }

    private static HttpTarget.Reply sources(HttpTarget target, int size) {
        Buffer body = paddedJson(size, "\"sourceIds\":[],\"folderIds\":[],\"deleteSessions\":false,");
        assertThat(body.length()).isEqualTo(size);
        return target.callBytes(HttpMethod.DELETE, "/api/graph/sources", "application/json", body,
                "Origin", target.origin());
    }

    private static HttpTarget.Reply customProvider(HttpTarget target, int size) {
        Buffer body = paddedJson(size, "\"authMode\":\"keyless\",");
        assertThat(body.length()).isEqualTo(size);
        return target.callBytes(HttpMethod.PATCH, "/api/custom-provider", "application/json", body,
                "Origin", target.origin(), "Sec-Fetch-Site", "same-origin");
    }
}
