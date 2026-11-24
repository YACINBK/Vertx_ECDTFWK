package org.naruprof.vertx.adapter;

import java.util.Map;
import java.util.Optional;

/**
 * The source's per-route request-body limits (assignment: "Bound uploads as they stream and
 * retain the source's per-route limits"). Every source reader refuses when the advertised
 * {@code Content-Length} or the streamed byte count is strictly greater than the limit.
 *
 * <p>Vert.x streams up to and including the chunk that crosses the limit, so a faithful NARU
 * port gives the source's own answer (which may be a 403/415 checked before size). The
 * {@link Limit#refusal} here is used only if NARU has not answered within the configured grace;
 * it is the source's exact 413 for that route.
 */
final class UploadLimits {
    private static final long MIB = 1024L * 1024L;

    record Limit(long maxBytes, String refusal, Map<String, String> headers) {
    }

    private static final Map<String, Limit> BY_TEMPLATE = Map.of(
            // app/api/graph/import/route.ts + lib/notes-import-limits.ts (MAX_IMPORT_BODY_BYTES)
            "/api/graph/import", new Limit(26 * MIB,
                    "{\"results\":[],\"error\":\"Import request is too large. Select fewer files.\"}", Map.of()),
            // src/server/plugin-documents.ts (MAX_DOCUMENT_BODY_BYTES) via plugin-transport.ts json()
            "/api/plugins/[id]/documents/markdown", new Limit(26 * MIB,
                    "{\"error\":\"Document upload is too large. Max 26 MiB including multipart metadata.\"}",
                    Map.of("cache-control", "no-store")),
            // src/server/web-subscription-http.ts (16384, HEADERS)
            "/api/subscriptions", new Limit(16_384, "{\"error\":\"Request too large.\"}",
                    Map.of("cache-control", "no-store", "referrer-policy", "no-referrer",
                            "x-content-type-options", "nosniff")),
            // src/server/custom-provider-http.ts (readBoundedJson 64 KiB)
            "/api/custom-provider", new Limit(64 * 1024, "{\"error\":\"Configuration body exceeds 64 KiB.\"}",
                    Map.of()));

    private UploadLimits() {
    }

    static Optional<Limit> forTemplate(String template) {
        return Optional.ofNullable(BY_TEMPLATE.get(template));
    }
}
