package org.naruprof.vertx.contract.facade;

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

    private static void requireDecimal(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || !value.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException(name + " must be an unsigned decimal string");
        }
    }
}
