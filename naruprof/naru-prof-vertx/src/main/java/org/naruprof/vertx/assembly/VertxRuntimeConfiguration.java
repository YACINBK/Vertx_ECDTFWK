package org.naruprof.vertx.assembly;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.PoolOptions;
import org.naruprof.vertx.adapter.PublicRequestTranslator;
import org.naruprof.vertx.adapter.PublicResponseWriter;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.naruprof.vertx.client.NaruHttpClient;
import org.naruprof.vertx.client.TwinHttpClient;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.facade.PublicApplicationFacade;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;
import org.naruprof.vertx.service.DefaultPublicApplicationFacade;
import org.springframework.context.annotation.Bean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Configuration;

/**
 * Composition root (Pyramid assembly layer): the only place where concrete implementations are
 * chosen and wired. The web adapter, the application service and the peer clients are plain
 * classes with no Spring types; this class builds them and owns the listener's start/stop.
 *
 * <p>Peer clients: Each peer gets its own
 * connection pool so a stuck Ditto/twin peer can never consume connections needed for learning
 * APIs, and so long-lived SSE streams (window events, turn streams, side chats) from several
 * windows do not exhaust the NARU pool (the Vert.x default is 5 per endpoint).
 */
@Configuration
public class VertxRuntimeConfiguration {

    @Bean(destroyMethod = "close")
    public Vertx vertx() {
        return Vertx.vertx();
    }

    @Bean
    public NaruFacade naruFacade(Vertx vertx, VertxProperties properties) {
        VertxProperties.Peers peers = properties.peers();
        HttpClient transport = vertx.createHttpClient(
                new HttpClientOptions()
                        .setConnectTimeout(Math.toIntExact(peers.naruConnectTimeout().toMillis()))
                        .setKeepAlive(true)
                        .setKeepAliveTimeout(Math.toIntExact(Math.max(1, peers.naruKeepAliveTimeout().toSeconds()))),
                new PoolOptions()
                        .setHttp1MaxSize(peers.naruMaxConnections())
                        .setMaxWaitQueueSize(peers.naruMaxConnections()));
        return new NaruHttpClient(transport, properties);
    }

    @Bean
    public TwinSummaryFacade twinSummaryFacade(Vertx vertx, VertxProperties properties) {
        VertxProperties.Peers peers = properties.peers();
        HttpClient transport = vertx.createHttpClient(
                new HttpClientOptions()
                        .setConnectTimeout(Math.toIntExact(peers.twinDeadline().toMillis()))
                        .setKeepAlive(true),
                new PoolOptions()
                        .setHttp1MaxSize(peers.twinMaxConnections())
                        .setMaxWaitQueueSize(peers.twinMaxConnections() * 4));
        return new TwinHttpClient(vertx, transport, properties);
    }

    @Bean
    public PublicApplicationFacade publicApplicationFacade(NaruFacade naru, TwinSummaryFacade twin) {
        return new DefaultPublicApplicationFacade(naru, twin);
    }

    @Bean
    public VertxHttpServer vertxHttpServer(Vertx vertx, VertxProperties properties, PublicApplicationFacade facade) {
        return new VertxHttpServer(vertx, properties, facade, new PublicRequestTranslator(), new PublicResponseWriter());
    }

    /**
     * Starts the public listener once the context is ready and stops it first on shutdown (highest
     * phase), so the graceful drain runs before the Vert.x instance is closed.
     */
    @Bean
    public SmartLifecycle publicListenerLifecycle(VertxHttpServer server) {
        return new SmartLifecycle() {
            @Override
            public void start() {
                server.start();
            }

            @Override
            public void stop() {
                server.stop();
            }

            @Override
            public boolean isRunning() {
                return server.isRunning();
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE;
            }
        };
    }
}
