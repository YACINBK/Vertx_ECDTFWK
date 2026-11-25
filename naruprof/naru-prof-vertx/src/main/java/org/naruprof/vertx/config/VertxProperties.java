package org.naruprof.vertx.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Typed startup configuration. Every secret is per-role (integration contract, "Profile,
 * addresses and trust"); none has a usable default outside the {@code dev} profile.
 */
@ConfigurationProperties(prefix = "naruprof.vertx")
public record VertxProperties(
        int port,
        String host,
        URI naruHttpUrl,
        URI twinUrl,
        String profileId,
        Security security,
        Peers peers,
        boolean demoEnabled
) {
    @ConstructorBinding
    public VertxProperties {
        // 0 = ephemeral port, for launchers that allocate endpoints dynamically and for tests.
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("naruprof.vertx.port must be between 0 and 65535");
        }
        Objects.requireNonNull(host, "naruprof.vertx.host");
        Objects.requireNonNull(naruHttpUrl, "naruprof.vertx.naru-http-url");
        Objects.requireNonNull(twinUrl, "naruprof.vertx.twin-url");
        requireText(profileId, "naruprof.vertx.profile-id (NARUPROF_PROFILE_ID)");
        Objects.requireNonNull(security, "naruprof.vertx.security");
        peers = peers == null ? Peers.defaults() : peers;
    }

    /** Per-role service credentials and the original LearnHarness public-boundary policy inputs. */
    public record Security(
            String gatewayToken,
            String rendererToken,
            String naruToken,
            String twinToken,
            String desktopApiSecret,
            @DefaultValue("false") boolean desktopServer,
            List<String> allowedHosts
    ) {
        public Security {
            requireText(gatewayToken, "naruprof.vertx.security.gateway-token (GATEWAY_TO_VERTX_TOKEN)");
            requireText(rendererToken, "naruprof.vertx.security.renderer-token (RENDERER_TO_VERTX_TOKEN)");
            requireText(naruToken, "naruprof.vertx.security.naru-token (VERTX_TO_NARU_TOKEN)");
            requireText(twinToken, "naruprof.vertx.security.twin-token (VERTX_TO_TWIN_TOKEN)");
            if (gatewayToken.equals(rendererToken)) {
                throw new IllegalArgumentException(
                        "gateway and renderer credentials must differ: they grant different access");
            }
            desktopApiSecret = desktopApiSecret == null ? "" : desktopApiSecret;
            allowedHosts = allowedHosts == null
                    ? List.of()
                    : allowedHosts.stream()
                            .map(String::trim)
                            .filter(value -> !value.isEmpty())
                            .map(value -> value.toLowerCase(java.util.Locale.ROOT))
                            .toList();
        }

        /** Mirrors {@code browserOnlyMode} in learnharness/src/server/desktop-access.ts. */
        public boolean browserOnlyMode() {
            return !desktopServer && desktopApiSecret.isEmpty();
        }
    }

    /** Per-peer deadlines, pool sizes and the twin circuit breaker. */
    public record Peers(
            @DefaultValue("2s") Duration naruConnectTimeout,
            @DefaultValue("256") int naruMaxConnections,
            /**
             * Idle time after which a pooled NARU connection is dropped. Must stay below the peer
             * server's own idle keep-alive timeout, or a request can be sent on a connection the
             * peer is closing (Node's default is 5 s; Servlet containers have their own).
             */
            @DefaultValue("4s") Duration naruKeepAliveTimeout,
            @DefaultValue("2s") Duration twinDeadline,
            @DefaultValue("8") int twinMaxConnections,
            @DefaultValue("3") int twinBreakerFailureThreshold,
            @DefaultValue("10s") Duration twinBreakerOpenDuration,
            /** After an upload crosses its source limit, how long NARU gets to give its own refusal. */
            @DefaultValue("2s") Duration uploadRefusalGrace,
            /** NARU breaker: consecutive transport failures (no response at all) that open it. */
            @DefaultValue("5") int naruBreakerFailureThreshold,
            @DefaultValue("5s") Duration naruBreakerOpenDuration,
            /** How long quick (non-streaming, non-long) routes wait for NARU's response headers. */
            @DefaultValue("30s") Duration naruHeaderDeadline,
            /** Graceful shutdown: how long in-flight finite requests may still finish. */
            @DefaultValue("10s") Duration shutdownGrace
    ) {
        public Peers {
            requirePositive(naruConnectTimeout, "naru-connect-timeout");
            requirePositive(twinDeadline, "twin-deadline");
            requirePositive(naruKeepAliveTimeout, "naru-keep-alive-timeout");
            requirePositive(twinBreakerOpenDuration, "twin-breaker-open-duration");
            requirePositive(uploadRefusalGrace, "upload-refusal-grace");
            requirePositive(naruBreakerOpenDuration, "naru-breaker-open-duration");
            requirePositive(naruHeaderDeadline, "naru-header-deadline");
            requirePositive(shutdownGrace, "shutdown-grace");
            if (naruBreakerFailureThreshold < 1) {
                throw new IllegalArgumentException("naruprof.vertx.peers.naru-breaker-failure-threshold must be positive");
            }
            if (naruMaxConnections < 1 || twinMaxConnections < 1 || twinBreakerFailureThreshold < 1) {
                throw new IllegalArgumentException("peer pool sizes and breaker threshold must be positive");
            }
        }

        public static Peers defaults() {
            return new Peers(Duration.ofSeconds(2), 256, Duration.ofSeconds(4), Duration.ofSeconds(2), 8, 3,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(2), 5, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(10));
        }

        private static void requirePositive(Duration value, String name) {
            if (value == null || value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("naruprof.vertx.peers." + name + " must be positive");
            }
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be configured");
        }
    }
}
