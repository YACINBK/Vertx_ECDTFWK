package org.naruprof.vertx.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.naruprof.vertx.reference.ReferenceStack.admission;
import static org.naruprof.vertx.reference.ReferenceStack.id;
import static org.naruprof.vertx.reference.ReferenceStack.record;

import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Phase 2, group 1: stream routes (side chats, side stop, steer, window events) against the
 * baseline, directly and through Vert.x.
 *
 * <p>Source behaviour pinned here (learnharness/src/server/side-chat.ts and the route handlers):
 * side answers stream as NDJSON ({@code thread}, {@code text}…, then {@code done} or
 * {@code error}); "closing/reloading a view does not kill the call"; only
 * {@code POST …/side-chats/[threadId]/stop} stops one (409 when none runs); steer answers
 * 200/400/404/409/412.
 */
@Tag("reference")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReferenceStreamRoutesTest {
    private ReferenceStack stack;
    private final Map<HttpTarget, Lesson> lessons = new HashMap<>();

    /** A chat with one completed teaching turn, per target. */
    private record Lesson(String chatId, String messageId) {
    }

    @BeforeAll
    void start() {
        stack = ReferenceStack.start();
        for (HttpTarget target : targets()) {
            stack.configureModel(target);
            String chat = id(target.call(HttpMethod.POST, "/api/chats", "{\"title\":\"Ratios\"}"));
            stack.model(target).scriptFor("Explain equivalent fractions", List.of("Fractions name ", "ratios."), List.of())
                    .release();
            assertThat(target.call(HttpMethod.POST, "/api/chat", admission(chat, "Explain equivalent fractions"))
                    .status()).isEqualTo(200);
            HttpTarget.Stream turn = target.open("/api/chats/" + chat + "/stream");
            HttpTarget.await(turn::ended, 30);
            lessons.put(target, new Lesson(chat, lastAssistantMessageId(target, chat)));
        }
    }

    @AfterAll
    void stop() {
        if (stack != null) {
            stack.close();
        }
    }

    private List<HttpTarget> targets() {
        return List.of(stack.direct(), stack.vertx());
    }

    @Test
    @Order(1)
    void sideChatAndSteerRefusalsMatchTheBaseline() {
        List<Step> steps = List.of(
                new Step("GET side-chats (empty)", (t, l) -> t.call(HttpMethod.GET, sides(l), null)),
                new Step("GET side-chats unknown chat 404", (t, l) -> t.call(HttpMethod.GET,
                        "/api/chats/chat_0_0/side-chats", null)),
                new Step("POST side-chats empty body 400", (t, l) -> t.call(HttpMethod.POST, sides(l), "{}")),
                new Step("POST side-chats without anchor 400", (t, l) -> t.call(HttpMethod.POST, sides(l),
                        "{\"text\":\"Why?\"}")),
                new Step("POST side-chats anchor not a teaching segment 400", (t, l) -> t.call(HttpMethod.POST,
                        sides(l), ask(new Lesson(l.chatId(), "msg_unknown"), "Why?", null))),
                new Step("PATCH side-chats/[threadId] invalid 400", (t, l) -> t.call(HttpMethod.PATCH,
                        sides(l) + "/thread_0", "{}")),
                new Step("PATCH side-chats/[threadId] unknown 404", (t, l) -> t.call(HttpMethod.PATCH,
                        sides(l) + "/thread_0", "{\"open\":false}")),
                new Step("POST side-chats/[threadId]/stop none running 409", (t, l) -> t.call(HttpMethod.POST,
                        sides(l) + "/thread_0/stop", null)),
                new Step("POST steer unknown chat 404", (t, l) -> t.call(HttpMethod.POST,
                        "/api/chats/chat_0_0/steer", steer("s0", "Faster"))),
                new Step("POST steer invalid input 400", (t, l) -> t.call(HttpMethod.POST,
                        "/api/chats/" + l.chatId() + "/steer", "{\"input\":{\"type\":\"text\"}}")),
                new Step("POST steer idle chat 409", (t, l) -> t.call(HttpMethod.POST,
                        "/api/chats/" + l.chatId() + "/steer", steer("s1", "Faster"))));
        assertSameAnswers(steps);
    }

    @Test
    @Order(2)
    void sideAnswerStreamsAsNdjsonSurvivesItsViewClosingAndSettlesOnce() {
        Map<HttpTarget, List<String>> shapes = new HashMap<>();
        Map<HttpTarget, JsonObject> settled = new HashMap<>();
        Map<HttpTarget, Integer> conflicts = new HashMap<>();
        for (HttpTarget target : targets()) {
            Lesson lesson = lessons.get(target);
            ScriptedModel model = stack.model(target);
            ScriptedModel.Turn answer = model.scriptFor("Why do ratios survive scaling?",
                    List.of("Because "), List.of("both parts scale together."));

            HttpTarget.Stream view = target.open(HttpMethod.POST, sides(lesson),
                    ask(lesson, "Why do ratios survive scaling?", "req-1"));
            HttpTarget.await(() -> view.text().contains("Because"), 30);
            assertThat(Normalizer.mediaType(view.contentType())).isEqualTo("application/x-ndjson");
            assertThat(view.ended()).as(target.name() + ": partial before done").isFalse();
            String threadId = new JsonObject(view.lines().getFirst()).getJsonObject("thread").getString("id");

            // A second question on a thread that is still answering is refused.
            HttpTarget.Reply busy = target.call(HttpMethod.POST, sides(lesson),
                    new JsonObject().put("threadId", threadId).put("text", "And then?").encode());
            conflicts.put(target, busy.status());

            // Closing the only view must not stop the side answer.
            view.disconnect();
            HttpTarget.Stream watch = target.open("/api/chats/" + lesson.chatId() + "/side-chats/" + threadId);
            HttpTarget.await(() -> watch.text().contains("Because"), 30);
            assertThat(model.abandoned()).as(target.name() + ": closing a view does not kill the call").isZero();

            answer.release();
            HttpTarget.await(watch::ended, 30);
            List<String> lines = watch.lines();
            assertThat(lines.stream().filter(line -> line.contains("\"type\":\"done\""))).hasSize(1);
            JsonObject done = new JsonObject(lines.getLast());
            assertThat(done.getString("type")).isEqualTo("done");
            assertThat(done.encode()).contains("Because both parts scale together.");
            shapes.put(target, collapsedTypes(lines));
            settled.put(target, new JsonObject(Normalizer.normalize(lines.getLast())));
        }
        assertThat(conflicts.get(stack.vertx())).isEqualTo(409).isEqualTo(conflicts.get(stack.direct()));
        assertThat(shapes.get(stack.vertx())).isEqualTo(shapes.get(stack.direct()));
        assertThat(settled.get(stack.vertx())).isEqualTo(settled.get(stack.direct()));
    }

    @Test
    @Order(3)
    void onlyTheExplicitStopEndsARunningSideAnswer() {
        Map<HttpTarget, List<JsonObject>> answers = new HashMap<>();
        for (HttpTarget target : targets()) {
            Lesson lesson = lessons.get(target);
            ScriptedModel model = stack.model(target);
            int abandonedBefore = model.abandoned();
            model.scriptFor("Is 3/6 also one half?", List.of("Partly "), List.of("never sent"));
            String threadId = threadId(target, lesson);

            HttpTarget.Stream view = target.open(HttpMethod.POST, sides(lesson),
                    new JsonObject().put("threadId", threadId).put("text", "Is 3/6 also one half?").encode());
            HttpTarget.await(() -> view.text().contains("Partly"), 30);

            HttpTarget.Reply stopped = target.call(HttpMethod.POST, sides(lesson) + "/" + threadId + "/stop", null);
            HttpTarget.await(view::ended, 30);
            HttpTarget.Reply again = target.call(HttpMethod.POST, sides(lesson) + "/" + threadId + "/stop", null);
            HttpTarget.Reply closeWindow = target.call(HttpMethod.PATCH, sides(lesson) + "/" + threadId,
                    "{\"open\":false}");
            HttpTarget.Reply listed = target.call(HttpMethod.GET, sides(lesson), null);

            assertThat(stopped.status()).isEqualTo(200);
            assertThat(model.abandoned()).as(target.name() + ": stop aborts the model call")
                    .isGreaterThan(abandonedBefore);
            answers.put(target, List.of(record("stop", stopped), record("stop again", again),
                    record("PATCH open:false", closeWindow), record("GET side-chats", listed),
                    new JsonObject().put("streamShape", new JsonArray(collapsedTypes(view.lines())))));
        }
        assertThat(answers.get(stack.vertx())).isEqualTo(answers.get(stack.direct()));
        ReferenceStack.assertGolden("stream-routes-side-stop.json", new JsonArray(answers.get(stack.vertx())));
    }

    @Test
    @Order(4)
    void steerIsAdmittedDuringALiveTurn() {
        Map<HttpTarget, JsonObject> answers = new HashMap<>();
        for (HttpTarget target : targets()) {
            Lesson lesson = lessons.get(target);
            ScriptedModel.Turn turn = stack.model(target).scriptFor("Now compare 2/3 and 4/6",
                    List.of("Compare "), List.of("cross-multiplying."));
            assertThat(target.call(HttpMethod.POST, "/api/chat", admission(lesson.chatId(), "Now compare 2/3 and 4/6"))
                    .status()).isEqualTo(200);
            HttpTarget.Stream stream = target.open("/api/chats/" + lesson.chatId() + "/stream");
            HttpTarget.await(() -> stream.text().contains("Compare"), 30);

            HttpTarget.Reply steered = target.call(HttpMethod.POST, "/api/chats/" + lesson.chatId() + "/steer",
                    steer("steer-1", "Use a picture"));

            turn.release();
            HttpTarget.await(stream::ended, 30);
            assertThat(stream.frames().getLast()).isEqualTo("data: [DONE]");
            answers.put(target, record("steer during live turn", steered));
        }
        assertThat(answers.get(stack.vertx())).isEqualTo(answers.get(stack.direct()));
        assertThat(answers.get(stack.vertx()).getInteger("status")).isEqualTo(200);
    }

    /** The window bus is long-lived: Vert.x must keep it open across the source's 25 s idle ping. */
    @Test
    @Order(5)
    void idleWindowEventStreamReceivesTheHeartbeatThroughVertx() {
        HttpTarget.Stream events = stack.vertx().open("/api/events");
        HttpTarget.await(() -> events.text().contains(": ping\n\n"), 35);
        assertThat(events.status()).isEqualTo(200);
        assertThat(events.ended()).isFalse();
        assertThat(events.failed()).isFalse();
        events.disconnect();
    }

    // ------------------------------------------------------------------ helpers

    private record Step(String label, java.util.function.BiFunction<HttpTarget, Lesson, HttpTarget.Reply> call) {
    }

    private void assertSameAnswers(List<Step> steps) {
        List<String> mismatches = new ArrayList<>();
        JsonArray transcript = new JsonArray();
        for (Step step : steps) {
            JsonObject expected = record(step.label(), step.call().apply(stack.direct(), lessons.get(stack.direct())));
            JsonObject actual = record(step.label(), step.call().apply(stack.vertx(), lessons.get(stack.vertx())));
            transcript.add(actual);
            if (!expected.equals(actual)) {
                mismatches.add(step.label() + "\n  direct: " + expected.encode() + "\n  vertx:  " + actual.encode());
            }
        }
        assertThat(mismatches).isEmpty();
        ReferenceStack.assertGolden("stream-routes-refusals.json", transcript);
    }

    private static String sides(Lesson lesson) {
        return "/api/chats/" + lesson.chatId() + "/side-chats";
    }

    private static String ask(Lesson lesson, String text, String requestId) {
        JsonObject body = new JsonObject().put("text", text).put("anchor", new JsonObject()
                .put("messageId", lesson.messageId())
                .put("partId", lesson.messageId() + "-t0")
                .put("blockIndex", 0)
                .put("blockText", "Fractions name ratios."));
        if (requestId != null) {
            body.put("requestId", requestId);
        }
        return body.encode();
    }

    private static String steer(String id, String text) {
        return new JsonObject().put("input", new JsonObject().put("type", "steer").put("id", id).put("text", text)).encode();
    }

    private static String lastAssistantMessageId(HttpTarget target, String chat) {
        JsonArray messages = new JsonObject(target.call(HttpMethod.GET, "/api/chats/" + chat, null).body())
                .getJsonArray("messages");
        for (int index = messages.size() - 1; index >= 0; index--) {
            JsonObject message = messages.getJsonObject(index);
            if ("assistant".equals(message.getString("role")) && message.getString("id") != null) {
                return message.getString("id");
            }
        }
        throw new AssertionError("no assistant message with an id in " + messages.encode());
    }

    private static String threadId(HttpTarget target, Lesson lesson) {
        JsonObject listed = new JsonObject(target.call(HttpMethod.GET, sides(lesson), null).body());
        Function<JsonObject, JsonArray> threads = json -> json.getJsonArray("threads", json.getJsonArray("sideChats"));
        JsonArray found = threads.apply(listed);
        assertThat(found).as(listed.encode()).isNotNull().isNotEmpty();
        return found.getJsonObject(0).getString("id");
    }

    /** NDJSON record types with consecutive repeats collapsed (partial-update count is timing). */
    private static List<String> collapsedTypes(List<String> lines) {
        List<String> types = new ArrayList<>();
        for (String line : lines) {
            String type = new JsonObject(line).getString("type");
            if (types.isEmpty() || !types.getLast().equals(type)) {
                types.add(type);
            }
        }
        return types;
    }
}
