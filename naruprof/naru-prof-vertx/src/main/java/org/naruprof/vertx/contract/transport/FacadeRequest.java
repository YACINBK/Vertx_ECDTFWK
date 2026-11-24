package org.naruprof.vertx.contract.transport;

import java.util.List;
import java.util.Objects;

/**
 * A public request handed to a peer facade.
 *
 * @param query    ordered (duplicate-preserving) decoded query values
 * @param rawQuery the query string exactly as received (without '?'), or {@code null} when the
 *                 request was built programmatically; peers forward it verbatim when present
 */
public record FacadeRequest(
        HttpMethod method,
        String path,
        List<QueryParameter> query,
        String rawQuery,
        List<Header> headers,
        RequestBody body
) {
    public FacadeRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(body, "body");
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("path must start with '/'");
        }
        query = List.copyOf(query);
        headers = List.copyOf(headers);
    }

    public FacadeRequest(HttpMethod method, String path, List<QueryParameter> query,
                         List<Header> headers, RequestBody body) {
        this(method, path, query, null, headers, body);
    }
}
