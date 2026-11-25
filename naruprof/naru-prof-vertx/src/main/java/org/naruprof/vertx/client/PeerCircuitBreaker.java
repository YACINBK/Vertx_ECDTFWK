package org.naruprof.vertx.client;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Minimal consecutive-failure circuit breaker (closed → open → half-open). Used for the twin
 * peer so a Ditto outage answers {@code twin_unavailable} immediately instead of tying up
 * connections and deadlines; learning APIs use a separate client and are unaffected.
 */
final class PeerCircuitBreaker {
    private final int failureThreshold;
    private final long openNanos;
    private final LongSupplier clock;
    private int consecutiveFailures;
    private long openedAt;
    private boolean open;
    private boolean probeInFlight;

    PeerCircuitBreaker(int failureThreshold, Duration openDuration, LongSupplier clock) {
        this.failureThreshold = failureThreshold;
        this.openNanos = openDuration.toNanos();
        this.clock = clock;
    }

    /** Returns true when a call may proceed. In half-open state exactly one probe is allowed. */
    synchronized boolean tryAcquire() {
        if (!open) {
            return true;
        }
        if (clock.getAsLong() - openedAt >= openNanos && !probeInFlight) {
            probeInFlight = true;
            return true;
        }
        return false;
    }

    synchronized void onSuccess() {
        consecutiveFailures = 0;
        open = false;
        probeInFlight = false;
    }

    synchronized void onFailure() {
        probeInFlight = false;
        consecutiveFailures++;
        if (open || consecutiveFailures >= failureThreshold) {
            open = true;
            openedAt = clock.getAsLong();
        }
    }

    /** The call ended without telling us anything about the peer (cancelled by the caller):
     *  only free a half-open probe slot so the next call can probe again. */
    synchronized void onAbandoned() {
        probeInFlight = false;
    }

    synchronized boolean isOpen() {
        return open;
    }
}
