package ai.epic.villagers.api;

import ai.epic.core.api.WorldPosition;
import java.util.Objects;
import java.util.Optional;

/**
 * A recorded policy owner reservation, not evidence of physical execution.
 *
 * @param reason exact English owner label; opaque policy text, not a native outcome
 * @param intendedTarget original retained policy target, empty when unknown; never the body's
 *     inferred destination, current position or an explanation of its medium or pose
 */
public record VillagerPolicyReservation(String reason, Optional<WorldPosition> intendedTarget) {
    /** Validates the label and requires explicit target uncertainty. */
    public VillagerPolicyReservation {
        Objects.requireNonNull(reason, "reason");
        if (reason.isBlank()) {
            throw new IllegalArgumentException("A policy reservation needs its recorded owner label.");
        }
        Objects.requireNonNull(intendedTarget, "intendedTarget");
    }
}
