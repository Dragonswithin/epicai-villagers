package ai.epic.villagers.population;

import java.util.Objects;

/**
 * One rule that keeps a resident, or the replacement of a dead one, from what it would do next: the rule, the value it
 * was read at and what would satisfy it. {@link VillagerReplacementWaits} reads those of a pending replacement and
 * {@code ai.epic.villagers.runtime.VillagerResidentWaits} those of a living resident; both name only rules the code
 * applies, with its own limits, and leave out what they could not read. Immutable.
 *
 * @param rule the rule, in one sentence
 * @param saw the value the rule was read at
 * @param satisfiedBy what would end the wait
 */
public record VillagerWait(String rule, String saw, String satisfiedBy) {
    /** Requires all three parts: a wait without its evidence explains nothing. */
    public VillagerWait {
        rule = required(rule, "rule");
        saw = required(saw, "saw");
        satisfiedBy = required(satisfiedBy, "satisfiedBy");
    }

    private static String required(final String value, final String part) {
        if (Objects.requireNonNull(value, part).isBlank()) {
            throw new IllegalArgumentException("A wait needs its " + part + ".");
        }
        return value;
    }
}
