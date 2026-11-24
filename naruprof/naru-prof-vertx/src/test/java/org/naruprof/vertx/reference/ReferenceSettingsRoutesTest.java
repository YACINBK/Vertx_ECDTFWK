package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.naruprof.vertx.reference.ReferenceStack.record;

import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.net.URLEncoder;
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
 * Phase 2, group 4: settings and configuration routes on the baseline, directly and through
 * Vert.x (keys, STT token, models, settings sections, prompt overrides, themes, subscriptions,
 * Claude Code, custom provider).
 *
 * <p>Safety: no provider key is ever saved and no Deepgram key exists, so nothing here can call
 * an external service (the STT route and model discovery would). Only refusals, local reads
 * and local writes are exercised. Settings sections are written back with their current value
 * (valid by construction).
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReferenceSettingsRoutesTest {
    private static final List<String> SECTIONS = List.of(
            "general", "chat", "agent", "appearance", "graph", "compaction", "models", "dictation", "claudeCode");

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
    void settingsAndConfigurationRoutesAnswerIdenticallyThroughVertx() {
        List<Step> steps = new ArrayList<>(List.of(
                new Step("GET /api/keys", t -> t.call(HttpMethod.GET, "/api/keys", null)),
                new Step("PUT /api/keys/[id] unknown key 404", t -> t.call(HttpMethod.PUT,
                        "/api/keys/NOT_A_KEY", "{\"value\":\"x\"}", "Origin", t.origin())),
                new Step("PUT /api/keys/[id] wrong body 400", t -> t.call(HttpMethod.PUT,
                        "/api/keys/OPENROUTER_API_KEY", "{}", "Origin", t.origin())),
                new Step("DELETE /api/keys/[id] unset key", t -> t.call(HttpMethod.DELETE,
                        "/api/keys/OPENROUTER_API_KEY", null, "Origin", t.origin())),
                new Step("GET /api/stt/token without key 503", t -> t.call(HttpMethod.GET, "/api/stt/token", null)),
                new Step("GET /api/models", t -> t.call(HttpMethod.GET, "/api/models", null)),
                new Step("GET /api/settings", t -> t.call(HttpMethod.GET, "/api/settings", null))));
        for (String section : SECTIONS) {
            steps.add(new Step("PUT /api/settings/" + section + " current value", t -> t.call(HttpMethod.PUT,
                    "/api/settings/" + section, currentSection(t, section), "Origin", t.origin())));
        }
        steps.addAll(List.of(
                new Step("PUT /api/settings/[section] invalid body 400", t -> t.call(HttpMethod.PUT,
                        "/api/settings/general", "[1,2]", "Origin", t.origin())),
                new Step("PUT /api/settings/[section] unknown section", t -> t.call(HttpMethod.PUT,
                        "/api/settings/no-such-section", "{}", "Origin", t.origin())),
                new Step("GET /api/settings/prompts", t -> t.call(HttpMethod.GET, "/api/settings/prompts", null)),
                new Step("PUT prompt override", t -> t.call(HttpMethod.PUT, "/api/settings/prompts/" + promptPath(t),
                        "{\"text\":\"Fixture override: be brief.\"}", "Origin", t.origin())),
                new Step("PUT prompt override, slash escaped inside one segment", t -> t.call(HttpMethod.PUT,
                        "/api/settings/prompts/" + URLEncoder.encode(promptPath(t), StandardCharsets.UTF_8),
                        "{\"text\":\"Fixture override (escaped).\"}", "Origin", t.origin())),
                new Step("PUT prompt override wrong body 400", t -> t.call(HttpMethod.PUT,
                        "/api/settings/prompts/" + promptPath(t), "{}", "Origin", t.origin())),
                new Step("PUT prompt override invalid path 400", t -> t.call(HttpMethod.PUT,
                        "/api/settings/prompts/..%2F..%2Fsecrets", "{\"text\":\"x\"}", "Origin", t.origin())),
                new Step("GET /api/settings/prompts after override", t -> t.call(HttpMethod.GET,
                        "/api/settings/prompts", null)),
                new Step("DELETE prompt override", t -> t.call(HttpMethod.DELETE,
                        "/api/settings/prompts/" + promptPath(t), null, "Origin", t.origin())),
                new Step("DELETE prompt override again", t -> t.call(HttpMethod.DELETE,
                        "/api/settings/prompts/" + promptPath(t), null, "Origin", t.origin())),
                new Step("GET /api/themes", t -> t.call(HttpMethod.GET, "/api/themes", null)),
                new Step("POST /api/themes invalid 400", t -> t.call(HttpMethod.POST, "/api/themes", "{}",
                        "Origin", t.origin())),
                new Step("POST /api/themes valid 201", t -> t.call(HttpMethod.POST, "/api/themes",
                        fixtureTheme(t), "Origin", t.origin())),
                new Step("POST /api/themes same name gets a suffix", t -> t.call(HttpMethod.POST, "/api/themes",
                        fixtureTheme(t), "Origin", t.origin())),
                new Step("DELETE /api/themes/[id]", t -> t.call(HttpMethod.DELETE, "/api/themes/fixture-theme",
                        null, "Origin", t.origin())),
                new Step("DELETE /api/themes/[id] again", t -> t.call(HttpMethod.DELETE, "/api/themes/fixture-theme",
                        null, "Origin", t.origin())),
                new Step("DELETE /api/themes/[id] builtin", t -> t.call(HttpMethod.DELETE,
                        "/api/themes/" + builtinThemeId(t), null, "Origin", t.origin())),
                new Step("GET /api/subscriptions without marker 403", t -> t.call(HttpMethod.GET,
                        "/api/subscriptions", null)),
                new Step("GET /api/subscriptions status", t -> t.call(HttpMethod.GET, "/api/subscriptions", null,
                        "x-learnharness-subscriptions", "1", "Sec-Fetch-Site", "same-origin")),
                new Step("GET /api/subscriptions/browser cross-context 403", t -> t.call(HttpMethod.GET,
                        "/api/subscriptions/browser?id=00000000-0000-0000-0000-000000000000", null)),
                new Step("GET /api/subscriptions/browser stale id 410", t -> t.call(HttpMethod.GET,
                        "/api/subscriptions/browser?id=00000000-0000-0000-0000-000000000000", null,
                        "Sec-Fetch-Site", "same-origin")),
                new Step("GET /api/claude-code without marker 403", t -> t.call(HttpMethod.GET, "/api/claude-code", null)),
                new Step("GET /api/claude-code status", t -> t.call(HttpMethod.GET, "/api/claude-code", null,
                        "x-learnharness-claude-code", "1", "Sec-Fetch-Site", "same-origin")),
                new Step("GET /api/custom-provider", t -> t.call(HttpMethod.GET, "/api/custom-provider", null)),
                new Step("PATCH /api/custom-provider stale 409", t -> t.call(HttpMethod.PATCH, "/api/custom-provider",
                        "{\"authMode\":\"keyless\"}", "Origin", t.origin(), "If-Match", "\"stale\"")),
                new Step("PATCH /api/custom-provider wrong content type 415", t -> t.call(HttpMethod.PATCH,
                        "/api/custom-provider", null, "Origin", t.origin(), "Content-Type", "text/plain")),
                new Step("DELETE /api/custom-provider disconnect", t -> t.call(HttpMethod.DELETE, "/api/custom-provider",
                        "{}", "Origin", t.origin(), "If-Match",
                        t.call(HttpMethod.GET, "/api/custom-provider", null).etag())),
                new Step("GET /api/models after disconnect", t -> t.call(HttpMethod.GET, "/api/models", null))));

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
        ReferenceStack.assertGolden("settings-routes.json", transcript);
    }

    // ---------------------------------------------------------------- discovery

    private static String currentSection(HttpTarget target, String section) {
        JsonObject settings = new JsonObject(target.call(HttpMethod.GET, "/api/settings", null).body())
                .getJsonObject("settings", new JsonObject());
        Object value = settings.getValue(section);
        return value instanceof JsonObject object ? object.encode() : "{}";
    }

    /** The first prompt segment path the baseline reports (e.g. "teacher/…"). */
    private static String promptPath(HttpTarget target) {
        JsonObject prompts = new JsonObject(target.call(HttpMethod.GET, "/api/settings/prompts", null).body());
        String found = findPath(prompts);
        assertThat(found).as("a prompt segment path in " + prompts.encode().substring(0, 200)).isNotNull();
        return found;
    }

    private static String findPath(Object node) {
        if (node instanceof JsonObject object) {
            if (object.getValue("path") instanceof String path && path.contains("/")) {
                return path;
            }
            for (String key : object.fieldNames()) {
                String found = findPath(object.getValue(key));
                if (found != null) {
                    return found;
                }
            }
        } else if (node instanceof JsonArray array) {
            for (Object item : array) {
                String found = findPath(item);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static JsonObject firstBuiltin(HttpTarget target) {
        JsonArray themes = new JsonObject(target.call(HttpMethod.GET, "/api/themes", null).body()).getJsonArray("themes");
        for (Object theme : themes) {
            JsonObject candidate = (JsonObject) theme;
            if (candidate.getBoolean("builtin", false)) {
                return candidate;
            }
        }
        return themes.getJsonObject(0);
    }

    private static String builtinThemeId(HttpTarget target) {
        return firstBuiltin(target).getString("id");
    }

    private static String fixtureTheme(HttpTarget target) {
        JsonObject theme = firstBuiltin(target).copy();
        theme.remove("id");
        theme.remove("builtin");
        return theme.put("name", "Fixture Theme").encode();
    }
}
