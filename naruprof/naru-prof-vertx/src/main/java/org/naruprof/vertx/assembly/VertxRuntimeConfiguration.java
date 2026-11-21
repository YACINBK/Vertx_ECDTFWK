package org.naruprof.vertx.assembly;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.ext.web.client.WebClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class VertxRuntimeConfiguration {

    @Bean(destroyMethod = "close")
    Vertx vertx() {
        return Vertx.vertx();
    }

    @Bean(destroyMethod = "close")
    WebClient webClient(Vertx vertx) {
        return WebClient.create(vertx);
    }

    @Bean(destroyMethod = "close")
    HttpClient httpClient(Vertx vertx) {
        return vertx.createHttpClient();
    }
}
