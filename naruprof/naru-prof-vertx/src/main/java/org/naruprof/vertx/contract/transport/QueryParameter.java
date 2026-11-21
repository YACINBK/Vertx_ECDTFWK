package org.naruprof.vertx.contract.transport;

import java.util.Objects;

public record QueryParameter(String name, String value) {
    public QueryParameter {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        if (name.isBlank()) {
            throw new IllegalArgumentException("query parameter name must not be blank");
        }
    }
}
