package org.naruprof.vertx;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.naruprof.vertx.config.VertxProperties;

@SpringBootApplication
@EnableConfigurationProperties(VertxProperties.class)
public class VertxFacadeApplication {

    public static void main(String[] args) {
        SpringApplication.run(VertxFacadeApplication.class, args);
    }
}
