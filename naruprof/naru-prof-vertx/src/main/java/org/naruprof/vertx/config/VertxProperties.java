package org.naruprof.vertx.config;

import java.net.URI;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "naruprof.vertx")
public record VertxProperties(
        int port,
        String host,
        URI naruHttpUrl,
        URI twinUrl,
        String profileId,
        String vertxToTwinToken
) {
    public VertxProperties {
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("naruprof.vertx.port must be between 1 and 65535");
        }
        Objects.requireNonNull(host, "naruprof.vertx.host");
        Objects.requireNonNull(naruHttpUrl, "naruprof.vertx.naru-http-url");
        Objects.requireNonNull(twinUrl, "naruprof.vertx.twin-url");
        Objects.requireNonNull(profileId, "naruprof.vertx.profile-id");
        if (profileId.isBlank()) {
            throw new IllegalArgumentException("naruprof.vertx.profile-id must not be blank");
        }
        Objects.requireNonNull(vertxToTwinToken, "naruprof.vertx.vertx-to-twin-token");
        if (vertxToTwinToken.isBlank()) {
            throw new IllegalArgumentException("naruprof.vertx.vertx-to-twin-token must not be blank");
        }
    }
}
