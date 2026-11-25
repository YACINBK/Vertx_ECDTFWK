package org.naruprof.vertx.contract.facade;

import java.math.BigInteger;
import java.util.Objects;

public record ProfileSummary(
        String profileId,
        String sequence,
        String teachingSessions,
        String practiceSessions,
        String propositions,
        String reasoningChains
) {
    public ProfileSummary {
        requireText(profileId, "profileId");
        requireDecimal(sequence, "sequence");
        requireDecimal(teachingSessions, "teachingSessions");
        requireDecimal(practiceSessions, "practiceSessions");
        requireDecimal(propositions, "propositions");
        requireDecimal(reasoningChains, "reasoningChains");
    }

    private static void requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    /** Unsigned decimal string within uint64 (contract: lossless interchange, validate bounds). */
    private static void requireDecimal(String value, String name) {
        Objects.requireNonNull(value, name);
        // ASCII only: Character.isDigit would also accept e.g. Arabic-Indic or fullwidth digits.
        if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException(name + " must be an unsigned decimal string");
        }
        if (new BigInteger(value).compareTo(UINT64_MAX) > 0) {
            throw new IllegalArgumentException(name + " exceeds uint64");
        }
    }

    private static final BigInteger UINT64_MAX = new BigInteger("18446744073709551615");
}
