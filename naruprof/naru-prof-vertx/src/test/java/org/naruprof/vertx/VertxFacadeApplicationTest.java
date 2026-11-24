package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.naruprof.vertx.adapter.VertxHttpServer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "naruprof.vertx.port=0")
@ActiveProfiles("dev")
class VertxFacadeApplicationTest {
    @Autowired
    private VertxHttpServer server;

    @Test
    void applicationContextStartsAndBindsTheListenerSynchronously() {
        assertThat(server.isRunning()).isTrue();
        assertThat(server.actualPort()).isPositive();
    }

    @Test
    void bindsOnlyTheConfiguredLoopbackInterface() throws Exception {
        java.net.InetAddress external = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .stream()
                .flatMap(network -> java.util.Collections.list(network.getInetAddresses()).stream())
                .filter(address -> !address.isLoopbackAddress() && address instanceof java.net.Inet4Address)
                .findFirst()
                .orElse(null);
        org.junit.jupiter.api.Assumptions.assumeTrue(external != null, "no non-loopback interface");

        try (java.net.Socket socket = new java.net.Socket()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> socket.connect(
                            new java.net.InetSocketAddress(external, server.actualPort()), 500))
                    .isInstanceOf(java.io.IOException.class);
        }
    }
}
