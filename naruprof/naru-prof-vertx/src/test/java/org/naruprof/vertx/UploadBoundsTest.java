package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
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
 * Upload bounds (assignment: "Bound uploads as they stream and retain the source's per-route
 * limits"). Exactly-at-limit passes in full; above the limit the peer's own refusal wins; a
 * silent peer is cut off after the grace with the source's 413; unbounded routes stream.
 */
class UploadBoundsTest {
    private static final int MIB = 1024 * 1024;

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
        client = clientVertx.createHttpClient();
    }

    @AfterEach
    void stop() {
        server.stop();
        peer.close();
        clientVertx.close().toCompletionStage().toCompletableFuture().join();
        facadeVertx.close().toCompletionStage().toCompletableFuture().join();
        peerVertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void importExactlyAtTheLimitIsRelayedInFull() {
        Outcome outcome = upload("/api/graph/import", ScriptedNaruPeer.IMPORT_LIMIT, MIB, false, null);

        assertThat(outcome.status()).isEqualTo(200);
        assertThat(new JsonObject(outcome.body()).getLong("bytes")).isEqualTo(ScriptedNaruPeer.IMPORT_LIMIT);
    }

    @Test
    void streamedImportOverTheLimitGetsThePeersOwnRefusal() {
        Outcome outcome = upload("/api/graph/import", ScriptedNaruPeer.IMPORT_LIMIT + MIB * 8L, MIB, false, null);

        assertThat(outcome.status()).isEqualTo(413);
        assertThat(outcome.body()).as("the peer's answer, not a Vert.x substitute")
                .isEqualTo(ScriptedNaruPeer.PEER_IMPORT_REFUSAL);
        assertThat(peer.uploadReceived()).as("the peer saw the overflow itself")
                .isGreaterThan(ScriptedNaruPeer.IMPORT_LIMIT);
        // That the relay itself stops after the limit is pinned by the silent-peer test below,
        // whose peer keeps reading everything it is given (this peer pauses on its own).
    }

    @Test
    void advertisedOversizeImportGetsThePeersImmediateRefusal() {
        Outcome outcome = upload("/api/graph/import", ScriptedNaruPeer.IMPORT_LIMIT + 1, MIB, true, null);

        assertThat(outcome.status()).isEqualTo(413);
        assertThat(outcome.body()).isEqualTo(ScriptedNaruPeer.PEER_IMPORT_REFUSAL);
    }

    @Test
    void silentPeerIsCutOffAfterTheGraceWithTheSourceRefusal() {
        Outcome outcome = upload("/api/subscriptions", 2L * MIB, 64 * 1024, false, null);

        assertThat(outcome.status()).isEqualTo(413);
        assertThat(outcome.body()).isEqualTo("{\"error\":\"Request too large.\"}");
        assertThat(outcome.response().getHeader("cache-control")).isEqualTo("no-store");
        assertThat(outcome.response().getHeader("referrer-policy")).isEqualTo("no-referrer");
        assertThat(outcome.response().getHeader("x-content-type-options")).isEqualTo("nosniff");
        await(() -> peer.uploadsClosedEarly() == 1);
        assertThat(peer.uploadReceived()).isLessThanOrEqualTo(16_384 + 64 * 1024);
    }

    /** Lock-step: each chunk is sent only after the peer counted the previous one. A buffering relay deadlocks. */
    @Test
    void unboundedRoutesStreamWithoutBuffering() {
        long total = 40L * MIB;
        Outcome outcome = upload("/api/sink", total, MIB, false, sent -> peer.uploadReceived() >= sent);

        assertThat(outcome.status()).isEqualTo(200);
        assertThat(new JsonObject(outcome.body()).getLong("bytes")).isEqualTo(total);
    }

    /**
     * Regression: an answer that arrives before the body was relayed must reset the private
     * request. Ending it instead frames a short body as complete and the pooled connection is
     * reused mid-body, so the peer reads the next request as the rest of this one.
     */
    @Test
    void earlyAnswerNeverDesynchronisesThePrivateConnection() {
        for (int round = 0; round < 3; round++) {
            Outcome early = upload("/api/early", 32L * MIB, MIB, true, null);
            assertThat(early.status()).isEqualTo(409);

            RequestOptions next = new RequestOptions().setMethod(HttpMethod.GET).setHost("127.0.0.1")
                    .setPort(server.actualPort()).setURI("/api/echo?round=" + round)
                    .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
            JsonObject echoed = client.request(next)
                    .compose(request -> request.send())
                    .compose(response -> response.body())
                    .map(Buffer::toJsonObject)
                    .toCompletionStage().toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join();
            assertThat(echoed.getString("uri")).isEqualTo("/api/echo?round=" + round);
        }
    }

    // ---------------------------------------------------------------- helpers

    @FunctionalInterface
    private interface Progress {
        boolean caughtUp(long sent);
    }

    private record Outcome(int status, String body, HttpClientResponse response) {
    }

    private Outcome upload(String path, long total, int chunkSize, boolean declareLength, Progress lockStep) {
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1")
                .setPort(server.actualPort()).setURI(path)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN)
                .putHeader("content-type", "multipart/form-data; boundary=fixture");
        HttpClientRequest request = client.request(options).toCompletionStage().toCompletableFuture().join();
        CompletableFuture<Outcome> outcome = new CompletableFuture<>();
        request.response().onSuccess(response -> response.body()
                .onSuccess(body -> outcome.complete(new Outcome(response.statusCode(), body.toString(), response)))
                .onFailure(outcome::completeExceptionally));
        if (declareLength) {
            request.putHeader("content-length", Long.toString(total));
        } else {
            request.setChunked(true);
        }
        Buffer chunk = Buffer.buffer(new byte[chunkSize]);
        long sent = 0;
        while (sent < total && !outcome.isDone()) {
            int size = (int) Math.min(chunkSize, total - sent);
            request.write(size == chunkSize ? chunk : chunk.getBuffer(0, size));
            sent += size;
            long expected = sent;
            if (lockStep != null) {
                await(() -> lockStep.caughtUp(expected));
            }
            await(() -> !request.writeQueueFull() || outcome.isDone());
        }
        if (!outcome.isDone()) {
            request.end();
        }
        return outcome.orTimeout(20, TimeUnit.SECONDS).join();
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10s");
            }
            try {
                Thread.sleep(2);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
    }
}
