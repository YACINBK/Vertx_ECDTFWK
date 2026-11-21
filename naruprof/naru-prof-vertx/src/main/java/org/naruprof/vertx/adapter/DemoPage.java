package org.naruprof.vertx.adapter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class DemoPage {
    private static final String CONTENT = load();

    private DemoPage() {
    }

    static String content() {
        return CONTENT;
    }

    private static String load() {
        try (InputStream stream = DemoPage.class.getResourceAsStream("/demo/index.html")) {
            if (stream == null) {
                throw new IllegalStateException("Demo page resource is missing");
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Unable to load demo page resource", error);
        }
    }
}
