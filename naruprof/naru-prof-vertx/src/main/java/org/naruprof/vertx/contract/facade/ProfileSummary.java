package org.naruprof.vertx.contract.facade;

import java.math.BigInteger;
import java.util.Objects;

/**
 * The twin summary for the configured profile. {@code body} and {@code contentType} are the exact
 * bytes and media type the twin answered (INTEGRATION-VERTX.md: "Pass through status, content type
 * and body"), kept after the fields were validated; the six-field constructor renders the contract
 * form for callers that have no twin answer of their own.
 */
public record ProfileSummary(
        String profileId,
        String sequence,
        String teachingSessions,
        String practiceSessions,
        String propositions,
        String reasoningChains,
        String body,
        String contentType
) {
    public ProfileSummary(String profileId, String sequence, String teachingSessions, String practiceSessions,
            String propositions, String reasoningChains) {
        this(profileId, sequence, teachingSessions, practiceSessions, propositions, reasoningChains,
                contractJson(profileId, sequence, teachingSessions, practiceSessions, propositions, reasoningChains),
                "application/json");
    }

    public ProfileSummary {
        requireText(body, "body");
        requireText(contentType, "contentType");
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

    private static String contractJson(String profileId, String sequence, String teachingSessions,
            String practiceSessions, String propositions, String reasoningChains) {
        return "{\"profileId\":" + quote(profileId) + ",\"sequence\":" + quote(sequence)
                + ",\"teachingSessions\":" + quote(teachingSessions) + ",\"practiceSessions\":" + quote(practiceSessions)
                + ",\"propositions\":" + quote(propositions) + ",\"reasoningChains\":" + quote(reasoningChains) + "}";
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static final BigInteger UINT64_MAX = new BigInteger("18446744073709551615");
}
