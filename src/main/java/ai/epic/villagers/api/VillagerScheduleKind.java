package ai.epic.villagers.api;

import java.util.Locale;

/**
 * Named character rhythms owned by Villagers. Public through
 * {@link VillagerResidentProfile#scheduleKind}.
 */
public enum VillagerScheduleKind {
    /** Heads home at dusk and sleeps through the night. */
    STANDARD,
    /** Turns in earlier and rises before most villagers. */
    EARLY_RISER,
    /** Stays up later and sleeps in. */
    NIGHT_OWL,
    /** Day watch: on duty through daylight, sleeps at night. */
    DAY_GUARD,
    /** Night watch: on duty through the night, sleeps during the day. */
    NIGHT_GUARD;

    /**
     * Parses a persisted name, defaulting blank input to {@link #STANDARD}.
     *
     * @param value enum name in any case
     * @return the rhythm
     * @throws IllegalArgumentException for an unknown non-blank name
     */
    public static VillagerScheduleKind parse(final String value) {
        if (value == null || value.isBlank()) {
            return STANDARD;
        }
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
