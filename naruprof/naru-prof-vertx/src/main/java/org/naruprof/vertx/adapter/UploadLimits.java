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
 * it is the source's exact refusal for that route (413, or 400 where the source treats size as an
 * input error). These five are every bounded body reader in the source (all callers of
 * bounded-form-data, custom-provider-body, web-subscription-http and source-organization).
 */
final class UploadLimits {
    private static final long MIB = 1024L * 1024L;

    record Limit(long maxBytes, int status, String refusal, Map<String, String> headers) {
    }

    private static final Map<String, Limit> BY_TEMPLATE = Map.of(
            // app/api/graph/import/route.ts + lib/notes-import-limits.ts (MAX_IMPORT_BODY_BYTES)
            "/api/graph/import", new Limit(26 * MIB, 413,
                    "{\"results\":[],\"error\":\"Import request is too large. Select fewer files.\"}", Map.of()),
            // src/server/plugin-documents.ts (MAX_DOCUMENT_BODY_BYTES) via plugin-transport.ts json()
            "/api/plugins/[id]/documents/markdown", new Limit(26 * MIB, 413,
                    "{\"error\":\"Document upload is too large. Max 26 MiB including multipart metadata.\"}",
                    Map.of("cache-control", "no-store")),
            // src/server/web-subscription-http.ts (16384, HEADERS)
            "/api/subscriptions", new Limit(16_384, 413, "{\"error\":\"Request too large.\"}",
                    Map.of("cache-control", "no-store", "referrer-policy", "no-referrer",
                            "x-content-type-options", "nosniff")),
            // src/server/custom-provider-http.ts (readBoundedJson 64 KiB)
            "/api/custom-provider", new Limit(64 * 1024, 413, "{\"error\":\"Configuration body exceeds 64 KiB.\"}",
                    Map.of()),
            // src/server/source-organization.ts readOrganizationAction (64 KiB; an input error, so 400)
            "/api/graph/sources", new Limit(64 * 1024, 400,
                    "{\"error\":\"Source organization request is too large.\"}", Map.of()));

    private UploadLimits() {
    }

    static Optional<Limit> forTemplate(String template) {
        return Optional.ofNullable(BY_TEMPLATE.get(template));
    }
}
