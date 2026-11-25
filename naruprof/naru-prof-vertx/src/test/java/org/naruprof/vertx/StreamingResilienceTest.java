package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.error.PeerFailure;
import org.naruprof.vertx.fixture.ScriptedNaruPeer;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;

/**
 * Phase 3: streaming under pressure through the real facade (public server → facade → NARU
 * client → scripted peer; separate Vert.x instances for client, facade and peer). Measurements are
 * written to target/phase3/timings.json for the Kong handoff.
 */
class StreamingResilienceTest {
    private static final int MIB = 1024 * 1024;
    private static final Map<String, Object> TIMINGS = new TreeMap<>();

    private Vertx peerVertx;
    private Vertx facadeVertx;
    private Vertx clientVertx;
    private ScriptedNaruPeer peer;
    private VertxHttpServer server;
    private HttpClient client;

    @BeforeEach
    void start() {
        peerVertx = Vertx.vertx();
        facadeVertx = Vertx.vertx();
        clientVertx = Vertx.vertx();
        peer = new ScriptedNaruPeer(peerVertx);
        VertxProperties properties = TestProperties.of(0, URI.create("http://127.0.0.1:" + peer.port()),
                URI.create("http://127.0.0.1:1"), "profile-1");
        server = new VertxHttpServer(facadeVertx, properties,
                new DefaultPublicApplicationFacade(
                        new VertxRuntimeConfiguration().naruFacade(facadeVertx, properties),
                        () -> CompletableFuture.failedFuture(new PeerFailure(PeerFailure.Kind.UNAVAILABLE, "none"))),
                new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
        client = clientVertx.createHttpClient(new HttpClientOptions(), new PoolOptions().setHttp1MaxSize(64));
    }

    @AfterEach
    void stop() {
        server.stop();
        peer.close();
        clientVertx.close().toCompletionStage().toCompletableFuture().join();
        facadeVertx.close().toCompletionStage().toCompletableFuture().join();
        peerVertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @AfterAll
    static void writeTimings() throws Exception {
        Path out = Path.of("target", "phase3", "timings.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, new JsonObject(new TreeMap<>(TIMINGS)).encodePrettily() + "\n", StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ backpressure

    /** A client that stops reading must stop the peer from writing: buffering stays bounded end to end. */
    @Test
    void slowConsumerBackpressureBoundsBufferingEndToEnd() {
        long total = 256L * MIB;
        Stream stream = open("/api/flood?bytes=" + total);
        await(() -> stream.received.get() >= 4L * MIB, 10);
        stream.response.pause();
        sleep(1000);
        long writtenAfterFirstSecond = peer.floodWritten();
        sleep(1000);
        long writtenAfterSecondSecond = peer.floodWritten();
        long consumed = stream.received.get();
        long depth = writtenAfterSecondSecond - consumed;

        assertThat(writtenAfterSecondSecond - writtenAfterFirstSecond)
                .as("while the client does not read, the peer cannot write (backpressure reached the peer)")
                .isLessThan(MIB);
        assertThat(depth).as("bytes in flight between peer and client stay bounded").isLessThan(64L * MIB);
        assertThat(writtenAfterSecondSecond).as("the peer was held back far below the stream size").isLessThan(total / 2);

        long resumedAt = System.nanoTime();
        stream.response.resume();
        await(() -> stream.ended, 60);
        double seconds = (System.nanoTime() - resumedAt) / 1e9;
        assertThat(stream.received.get()).isEqualTo(total);
        assertThat(stream.failed).isFalse();

        TIMINGS.put("backpressure", Map.of(
                "streamBytes", total,
                "inFlightDepthBytesWhilePaused", depth,
                "peerProgressDuringPausedSecondBytes", writtenAfterSecondSecond - writtenAfterFirstSecond,
                "drainThroughputMiBPerSecond", Math.round(((total - consumed) / (double) MIB) / seconds)));
    }

    @Test
    void clientLeavingMidStreamReleasesTheWritingPeer() {
        Stream stream = open("/api/flood?bytes=" + (1024L * MIB));
        await(() -> stream.received.get() >= 2L * MIB, 10);
        stream.request.connection().close();

        await(() -> peer.floodsClosedEarly() == 1, 5);
        long released = peer.floodWritten();
        sleep(300);
        assertThat(peer.floodWritten()).as("the peer stops writing once released").isEqualTo(released);
    }

    // ------------------------------------------------------------------ incremental delivery

    /** A slow producer: every frame reaches the client as it is written, not batched. */
    @Test
    void slowProducerFramesArriveAsTheyAreWritten() {
        int frames = 20;
        List<Long> arrivals = new ArrayList<>();
        Stream stream = open("/api/drip?frames=" + frames + "&everyMs=50", text -> {
            Matcher seq = Pattern.compile("\"seq\":").matcher(text);
            int count = 0;
            while (seq.find()) {
                count++;
            }
            synchronized (arrivals) {
                while (arrivals.size() < count) {
                    arrivals.add(System.nanoTime());
                }
            }
        });
        await(() -> stream.ended, 15);
        List<Long> written = peer.dripWrittenAt();
        assertThat(arrivals).hasSize(frames);
        assertThat(written).hasSize(frames);

        long[] latencies = new long[frames];
        for (int index = 0; index < frames; index++) {
            latencies[index] = TimeUnit.NANOSECONDS.toMicros(arrivals.get(index) - written.get(index));
        }
        long[] sorted = latencies.clone();
        java.util.Arrays.sort(sorted);
        assertThat(arrivals.getFirst()).as("the first frame arrives before the last is written").isLessThan(written.getLast());
        assertThat(sorted[frames - 1]).as("max frame latency through the facade (µs)").isLessThan(200_000);
        assertThat(stream.text()).endsWith("data: [DONE]\n\n");

        TIMINGS.put("frameLatencyMicros", Map.of(
                "firstFrame", latencies[0], "p50", sorted[frames / 2], "p95", sorted[(int) Math.ceil(frames * 0.95) - 1],
                "max", sorted[frames - 1], "frames", frames, "producerIntervalMs", 50));
    }

    @Test
    void errorFrameFollowedBySettlementIsRelayedExactlyInOrder() {
        Stream stream = open("/api/error-then-settle");
        await(() -> stream.ended, 10);
        assertThat(stream.text()).isEqualTo(
                "data: {\"type\":\"message_update\",\"text\":\"partial\"}\n\n"
                        + "data: {\"type\":\"error\",\"error\":\"provider failed\"}\n\n"
                        + "data: {\"type\":\"turn-settled\",\"saveFailed\":true}\n\n"
                        + "data: [DONE]\n\n");
    }

    // ------------------------------------------------------------------ reattach races

    /** Reattach before, during and after settlement: each view settles exactly once, never duplicated. */
    @Test
    void reattachRacingSettlementSettlesEveryViewExactlyOnce() {
        for (int round = 0; round < 40; round++) {
            assertThat(exchange(HttpMethod.POST, "/api/chat", "{\"chatId\":\"chat_1\"}").status).isEqualTo(200);
            Stream first = open("/api/chats/chat_1/stream");
            await(() -> peer.turnSubscribers() >= 1, 5);
            peer.emitPartial("round " + round);

            int delayMs = ThreadLocalRandom.current().nextInt(0, 15);
            String answer = "answer " + round;
            CompletableFuture<Void> settled = CompletableFuture.runAsync(() -> {
                sleep(delayMs);
                peer.settle(answer);
            });
            Stream second = open("/api/chats/chat_1/stream");
            settled.join();
            await(() -> first.ended && second.ended, 10);

            for (Stream view : List.of(first, second)) {
                assertThat(count(view.text(), "\"type\":\"turn-settled\"")).as("round " + round).isEqualTo(1);
                assertThat(count(view.text(), "data: [DONE]\n\n")).as("round " + round).isEqualTo(1);
                assertThat(view.text()).endsWith("data: [DONE]\n\n");
                assertThat(view.failed).isFalse();
            }
        }
    }

    // ------------------------------------------------------------------ isolation

    /** Stalled streams (clients not reading) must not slow other chats' requests or streams. */
    @Test
    void stalledStreamsDoNotDelayOtherChats() {
        long[] quiet = latencies(100);
        List<Stream> stalled = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            Stream stream = open("/api/flood?bytes=" + (512L * MIB));
            await(() -> stream.received.get() >= MIB, 10);
            stream.response.pause();
            stalled.add(stream);
        }
        long[] underStall = latencies(100);
        Stream drip = open("/api/drip?frames=5&everyMs=20");
        await(() -> drip.ended, 10);

        long quietP95 = percentile(quiet, 95);
        long stallP95 = percentile(underStall, 95);
        assertThat(stallP95).as("admission p95 (µs) with 4 stalled streams vs %d µs without", quietP95)
                .isLessThan(Math.max(200_000, quietP95 * 5));
        assertThat(drip.text()).endsWith("data: [DONE]\n\n");
        stalled.forEach(stream -> stream.request.connection().close());

        TIMINGS.put("isolationMicros", Map.of(
                "requestsPerSample", 100, "stalledStreams", 4,
                "quietP50", percentile(quiet, 50), "quietP95", quietP95,
                "underStallP50", percentile(underStall, 50), "underStallP95", stallP95));
    }

    // ------------------------------------------------------------------ helpers

    private long[] latencies(int requests) {
        long[] micros = new long[requests];
        for (int index = 0; index < requests; index++) {
            long started = System.nanoTime();
            Reply reply = exchange(HttpMethod.POST, "/api/chats", "{\"title\":\"Isolation\"}");
            micros[index] = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - started);
            assertThat(reply.status).isEqualTo(200);
        }
        return micros;
    }

    private static long percentile(long[] values, int percentile) {
        long[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        return sorted[Math.max(0, (int) Math.ceil(sorted.length * percentile / 100.0) - 1)];
    }

    private RequestOptions authorized(HttpMethod method, String uri) {
        return new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(server.actualPort()).setURI(uri)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
    }

    private record Reply(int status, String body) {
    }

    private Reply exchange(HttpMethod method, String uri, String json) {
        RequestOptions options = authorized(method, uri).putHeader("content-type", "application/json");
        return client.request(options)
                .compose(request -> request.send(json))
                .compose(response -> response.body().map(body -> new Reply(response.statusCode(), body.toString())))
                .toCompletionStage().toCompletableFuture().orTimeout(10, TimeUnit.SECONDS).join();
    }

    /** A streamed GET whose bytes are counted (not retained beyond 1 MiB of text). */
    private static final class Stream {
        volatile HttpClientRequest request;
        volatile HttpClientResponse response;
        final AtomicLong received = new AtomicLong();
        final StringBuilder text = new StringBuilder();
        volatile boolean ended;
        volatile boolean failed;

        String text() {
            synchronized (text) {
                return text.toString();
            }
        }
    }

    private Stream open(String uri) {
        return open(uri, ignored -> { });
    }

    private Stream open(String uri, java.util.function.Consumer<String> onText) {
        Stream stream = new Stream();
        CompletableFuture<Void> headers = new CompletableFuture<>();
        client.request(authorized(HttpMethod.GET, uri)).onSuccess(request -> {
            stream.request = request;
            request.response().onSuccess(response -> {
                stream.response = response;
                response.handler((Buffer chunk) -> {
                    stream.received.addAndGet(chunk.length());
                    String snapshot = null;
                    synchronized (stream.text) {
                        if (stream.text.length() < MIB) {
                            stream.text.append(chunk.toString(StandardCharsets.UTF_8));
                            snapshot = stream.text.toString();
                        }
                    }
                    if (snapshot != null) {
                        onText.accept(snapshot);
                    }
                });
                response.endHandler(ignored -> stream.ended = true);
                response.exceptionHandler(ignored -> stream.failed = true);
                headers.complete(null);
            }).onFailure(headers::completeExceptionally);
            request.end();
        }).onFailure(headers::completeExceptionally);
        headers.orTimeout(10, TimeUnit.SECONDS).join();
        return stream;
    }

    private static int count(String text, String needle) {
        Matcher matcher = Pattern.compile(Pattern.quote(needle)).matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void await(BooleanSupplier condition, int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + seconds + "s");
            }
            sleep(5);
        }
    }
}
