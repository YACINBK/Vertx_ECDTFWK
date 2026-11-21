package org.naruprof.vertx.contract.transport;

import java.util.List;
import java.util.Objects;

public record FacadeRequest(
        HttpMethod method,
        String path,
        List<QueryParameter> query,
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
}
