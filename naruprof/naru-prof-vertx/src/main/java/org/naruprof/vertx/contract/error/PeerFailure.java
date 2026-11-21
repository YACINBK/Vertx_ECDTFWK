package org.naruprof.vertx.contract.error;

public final class PeerFailure extends RuntimeException {
    public enum Kind {
        UNAVAILABLE,
        DEADLINE_EXCEEDED,
        AUTHENTICATION,
        INVALID_RESPONSE,
        CANCELLED,
        NOT_FOUND
    }

    private final Kind kind;

    public PeerFailure(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public PeerFailure(Kind kind, String message) {
        this(kind, message, null);
    }

    public Kind kind() {
        return kind;
    }
}
