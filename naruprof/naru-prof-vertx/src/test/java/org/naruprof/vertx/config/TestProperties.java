package org.naruprof.vertx.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/** Fixture-only configuration. The credentials are placeholders, never real secrets. */
public final class TestProperties {
    public static final String GATEWAY_TOKEN = "fixture-gateway-to-vertx";
    public static final String RENDERER_TOKEN = "fixture-renderer-to-vertx";
    public static final String NARU_TOKEN = "fixture-vertx-to-naru";
    public static final String TWIN_TOKEN = "twin-secret";
    public static final String DESKTOP_SECRET = "d".repeat(64);

    private TestProperties() {
    }

    public static VertxProperties of(int port, URI naruUrl, URI twinUrl, String profileId) {
        return new VertxProperties(port, "127.0.0.1", naruUrl, twinUrl, profileId,
                browserSecurity(List.of()), fastPeers(), false);
    }

    public static VertxProperties withSecurity(int port, URI naruUrl, VertxProperties.Security security) {
        return new VertxProperties(port, "127.0.0.1", naruUrl, URI.create("http://127.0.0.1:1"),
                "profile-1", security, fastPeers(), false);
    }

    public static VertxProperties.Security browserSecurity(List<String> allowedHosts) {
        return new VertxProperties.Security(GATEWAY_TOKEN, RENDERER_TOKEN, NARU_TOKEN, TWIN_TOKEN,
                "", false, allowedHosts);
    }

    public static VertxProperties.Security desktopSecurity() {
        return new VertxProperties.Security(GATEWAY_TOKEN, RENDERER_TOKEN, NARU_TOKEN, TWIN_TOKEN,
                DESKTOP_SECRET, true, List.of());
    }

    public static VertxProperties.Peers fastPeers() {
        return new VertxProperties.Peers(Duration.ofMillis(500), 64, Duration.ofSeconds(4), Duration.ofMillis(500), 4, 2,
                Duration.ofMillis(300), Duration.ofMillis(300), 5, Duration.ofMillis(300), Duration.ofSeconds(5),
                Duration.ofSeconds(3));
    }
}
