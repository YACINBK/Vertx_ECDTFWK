package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Every row of {@code contracts/learnharness-routes.md} × every declared method, plus one
 * undeclared method per row (explicit refusal), sent with minimal input to the baseline directly
 * and through Vert.x. Status, media type and normalised body must match. Breadth, not depth:
 * Phase 2 adds route-specific scenarios. Long-lived streams are covered by the core tests.
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReferenceInventorySweepTest {
    private static final Path INVENTORY = Path.of("implementation-prompts", "contracts", "learnharness-routes.md");
    private static final Path GOLDEN = Path.of("src", "test", "resources", "golden", "inventory-sweep.json");
    private static final Set<String> LONG_LIVED = Set.of("/api/events", "/api/chats/[id]/stream");
    private static final List<String> METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE");

    private Vertx vertx;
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

    record Row(String template, Set<String> methods) {
    }

    static List<Row> inventory() throws IOException {
        Pattern row = Pattern.compile("^\\| `([^`]+)` \\| ([A-Z, ]+) \\|");
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(INVENTORY, StandardCharsets.UTF_8)) {
            Matcher matcher = row.matcher(line);
            if (matcher.find()) {
                Set<String> methods = new LinkedHashSet<>();
                for (String method : matcher.group(2).split(",")) {
                    methods.add(method.trim());
                }
                rows.add(new Row(matcher.group(1), methods));
            }
        }
        return rows;
    }

    @Test
    void everyInventoryRowAnswersIdenticallyThroughVertx() throws IOException {
        List<Row> rows = inventory();
        assertThat(rows).as("route inventory rows").hasSize(46);

        JsonArray transcript = new JsonArray();
        List<String> mismatches = new ArrayList<>();
        int calls = 0;
        for (Row row : rows) {
            if (LONG_LIVED.contains(row.template())) {
                continue;
            }
            String uri = concrete(row.template());
            List<String> methods = new ArrayList<>(row.methods());
            METHODS.stream().filter(method -> !row.methods().contains(method)).findFirst().ifPresent(methods::add);
            for (String method : methods) {
                String label = method + " " + row.template() + (row.methods().contains(method) ? "" : " (undeclared)");
                String body = method.equals("GET") || method.equals("HEAD") || method.equals("DELETE") ? null : "{}";
                JsonObject expected = record(label, direct.call(HttpMethod.valueOf(method), uri, body, "Origin", direct.origin()));
                JsonObject actual = record(label, throughVertx.call(HttpMethod.valueOf(method), uri, body,
                        "Origin", throughVertx.origin()));
                calls++;
                transcript.add(actual);
                if (!expected.equals(actual)) {
                    mismatches.add(label + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
                }
            }
        }

        assertThat(calls).isGreaterThanOrEqualTo(80);
        assertThat(mismatches).as("route answers changed by Vert.x").isEmpty();
        writeGolden(transcript);
    }

    /** Concrete path for a template: unknown IDs, so handlers answer without side effects. */
    private static String concrete(String template) {
        return template
                .replace("[...file]", "missing/file.js")
                .replace("[...segment]", "missing")
                .replace("[snapshotId]", "snapshot_0")
                .replace("[threadId]", "thread_0")
                .replace("[section]", "general")
                .replace("[id]", "chat_0_0");
    }

    private static JsonObject record(String label, HttpTarget.Reply reply) {
        return new JsonObject()
                .put("call", label)
                .put("status", reply.status())
                .put("mediaType", Normalizer.mediaType(reply.contentType()))
                .put("body", Normalizer.normalize(reply.body()));
    }

    private static void writeGolden(JsonArray transcript) throws IOException {
        String rendered = transcript.encodePrettily() + "\n";
        if (Boolean.getBoolean("golden.update") || !Files.exists(GOLDEN)) {
            Files.createDirectories(GOLDEN.getParent());
            Files.writeString(GOLDEN, rendered, StandardCharsets.UTF_8);
            return;
        }
        assertThat(rendered).as("golden " + GOLDEN + " (rerun with -Dgolden.update=true if the baseline changed)")
                .isEqualTo(Files.readString(GOLDEN, StandardCharsets.UTF_8));
    }
}
