package org.naruprof.vertx.contract.transport;

import java.util.List;
import java.util.Objects;

public record FacadeResponse(
        int status,
        List<Header> headers,
        ResponseBody body
) {
    public FacadeResponse {
        if (status < 100 || status > 599) {
            throw new IllegalArgumentException("status must be an HTTP status code");
        }
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(body, "body");
        headers = List.copyOf(headers);
    }
}
