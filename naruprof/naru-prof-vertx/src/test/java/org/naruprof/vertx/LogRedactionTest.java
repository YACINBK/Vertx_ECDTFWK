package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.assembly.VertxRuntimeConfiguration;
import org.naruprof.vertx.config.TestProperties;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.fixture.ScriptedNaruPeer;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;
import org.slf4j.LoggerFactory;

/**
 * Contract: "Log correlation, path template, duration and status without recording request bodies,
 * paths to learner files, keys or model context." Runs the shipped logback-spring.xml and captures
 * every event while requests carry secrets in every place a secret can travel.
 */
class LogRedactionTest {
    private static final List<String> SECRETS = List.of(
            "sk-QUERY-SECRET", "COOKIE-SECRET", "DESKTOP-SECRET-VALUE", "sk-BODY-SECRET", "MODEL-CONTEXT-SECRET",
            "private-notes", "/home/learner", "sk-WRONG-SECRET", "sk-UPLOAD-SECRET",
            TestProperties.GATEWAY_TOKEN, TestProperties.NARU_TOKEN, TestProperties.TWIN_TOKEN);

    @Test
    void secretsLearnerPathsQueryValuesAndBodiesNeverReachTheLogs() throws Exception {
        LoggerContext logging = (LoggerContext) LoggerFactory.getILoggerFactory();
        logging.reset();
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(logging);
        configurator.doConfigure(Path.of("src", "main", "resources", "logback-spring.xml").toFile());
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.setContext(logging);
        captured.start();
        Logger root = logging.getLogger(Logger.ROOT_LOGGER_NAME);
        root.addAppender(captured);
        assertThat(logging.getLogger("io.netty").getEffectiveLevel()).isEqualTo(Level.WARN);
        assertThat(logging.getLogger("io.vertx").getEffectiveLevel()).isEqualTo(Level.WARN);

        Vertx vertx = Vertx.vertx();
        ScriptedNaruPeer peer = new ScriptedNaruPeer(vertx);
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        VertxProperties properties = TestProperties.of(0, URI.create("http://127.0.0.1:" + peer.port()),
                URI.create("http://127.0.0.1:" + closed), "profile-1");
        VertxHttpServer server = new VertxHttpServer(vertx, properties,
                new DefaultPublicApplicationFacade(new VertxRuntimeConfiguration().naruFacade(vertx, properties),
                        new VertxRuntimeConfiguration().twinSummaryFacade(vertx, properties)),
                new PublicRequestTranslator(), new PublicResponseWriter());
        server.start();
        HttpClient client = vertx.createHttpClient();
        try {
            int port = server.actualPort();
            send(client, port, HttpMethod.GET, "/api/echo?apiKey=sk-QUERY-SECRET", null,
                    "cookie", "session=COOKIE-SECRET", "x-learnharness-desktop", "DESKTOP-SECRET-VALUE");
            send(client, port, HttpMethod.POST, "/api/chat",
                    "{\"chatId\":\"chat_1\",\"key\":\"sk-BODY-SECRET\",\"input\":{\"type\":\"text\",\"text\":\"MODEL-CONTEXT-SECRET\"}}");
            send(client, port, HttpMethod.GET, "/api/plugins/notes/assets/home/learner/private-notes.md", null);
            send(client, port, HttpMethod.GET, "/api/settings", null, "authorization", "Bearer sk-WRONG-SECRET");
            send(client, port, HttpMethod.POST, "/api/subscriptions", "{\"pad\":\"" + "sk-UPLOAD-SECRET".repeat(2_000) + "\"}");
            send(client, port, HttpMethod.GET, "/api/fail-after-headers", null);
            send(client, port, HttpMethod.GET, "/api/naruprof/twin/summary", null);
        } finally {
            server.stop();
            peer.close();
            vertx.close().toCompletionStage().toCompletableFuture().join();
            root.detachAppender(captured);
        }

        StringBuilder everything = new StringBuilder();
        for (ILoggingEvent event : captured.list) {
            everything.append(event.getLoggerName()).append(' ').append(event.getFormattedMessage()).append('\n');
            if (event.getThrowableProxy() != null) {
                everything.append(ThrowableProxyUtil.asString(event.getThrowableProxy())).append('\n');
            }
        }
        String logs = everything.toString();
        for (String secret : SECRETS) {
            assertThat(logs).as("logs must not contain %s", secret).doesNotContain(secret);
        }
        // The access log is there, and it records the route TEMPLATE, never the learner's path.
        // Fixture-only routes (/api/echo, /api/fail-after-headers) are not in the inventory, so they are
        // logged as /api/<unlisted>, never by their concrete path.
        assertThat(logs).contains("naruprof.vertx.access").contains("route=/api/plugins/[id]/assets/[...file]")
                .contains("route=/api/<unlisted>").contains("status=401").contains("route=/api/naruprof/twin/summary");
        // Every exchange is logged exactly once, including the stream reset after headers.
        assertThat(captured.list.stream().filter(event -> event.getLoggerName().equals("naruprof.vertx.access")).count())
                .isEqualTo(7);
        assertThat(logs).contains("outcome=disconnected");
    }

    private static void send(HttpClient client, int port, HttpMethod method, String uri, String json, String... headers) {
        RequestOptions options = new RequestOptions().setMethod(method).setHost("127.0.0.1").setPort(port).setURI(uri)
                .putHeader("Authorization", "Bearer " + TestProperties.GATEWAY_TOKEN);
        for (int index = 0; index + 1 < headers.length; index += 2) {
            options.putHeader(headers[index], headers[index + 1]);
        }
        if (json != null) {
            options.putHeader("content-type", "application/json");
        }
        client.request(options)
                .compose(request -> json == null ? request.send() : request.send(Buffer.buffer(json)))
                .compose(response -> response.body().recover(error -> io.vertx.core.Future.succeededFuture(Buffer.buffer())))
                .recover(error -> io.vertx.core.Future.succeededFuture(Buffer.buffer()))
                .toCompletionStage().toCompletableFuture().orTimeout(15, TimeUnit.SECONDS).join();
    }
}
