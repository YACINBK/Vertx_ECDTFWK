package org.naruprof.vertx.assembly;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.PoolOptions;
import org.naruprof.vertx.client.NaruHttpClient;
import org.naruprof.vertx.client.TwinHttpClient;
import org.naruprof.vertx.config.VertxProperties;
import org.naruprof.vertx.contract.facade.NaruFacade;
import org.naruprof.vertx.contract.facade.TwinSummaryFacade;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Composition root for the Vert.x runtime and the private peer clients. Each peer gets its own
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
}
