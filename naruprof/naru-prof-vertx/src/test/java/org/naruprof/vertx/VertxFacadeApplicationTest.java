package org.naruprof.vertx;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(
        properties = {
                "naruprof.vertx.port=18081",
                "naruprof.vertx.profile-id=test-profile"
        })
class VertxFacadeApplicationTest {

    @Test
    void applicationContextStarts() {
        assertThat(true).isTrue();
    }
}
