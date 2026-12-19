package ai.epic.villagers.schedule;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Owns village-character schedule timing, rhythm selection, and player-facing descriptions.
 *
 * <p>Each {@link VillagerScheduleKind} maps to one {@link VillagerDailyWindow}; the runtime
 * reads the window against the resident's world time to drive return-home, sleep, and wake
 * intent. Core receives only the resulting navigation and bed requests.</p>
 */
public final class VillagerScheduleCatalog {
    private VillagerScheduleCatalog() {
    }

    /**
     * Returns the day window for a rhythm.
     *
     * @param kind rhythm, null meaning {@link VillagerScheduleKind#STANDARD}
     * @return the window
     */
    public static VillagerDailyWindow window(final VillagerScheduleKind kind) {
        final VillagerScheduleKind selected = kind == null
            ? VillagerScheduleKind.STANDARD
            : kind;
        return switch (selected) {
            case STANDARD -> new VillagerDailyWindow(10_500, 12_500, 0);
            case EARLY_RISER -> new VillagerDailyWindow(9_500, 12_500, 0);
            case NIGHT_OWL -> new VillagerDailyWindow(11_000, 12_500, 1_000);
            case DAY_GUARD -> new VillagerDailyWindow(10_000, 12_500, 0);
            case NIGHT_GUARD -> new VillagerDailyWindow(23_000, 1_000, 11_000);
        };
    }

    /**
     * Selects one stable named rhythm from village role and character cues.
     *
     * @param subjectId stable character identity used as the deterministic tie-breaker
     * @param roleId profession identifier
     * @param behaviorProfileId optional behavior profile hint such as {@code village-guard}
     * @param characterCues free-text personality cues, possibly null
     * @return the rhythm
     */
    public static VillagerScheduleKind defaultKind(
        final UUID subjectId,
        final String roleId,
        final String behaviorProfileId,
        final Collection<String> characterCues
    ) {
        final String behavior = normalize(behaviorProfileId);
        if ("village-guard".equals(behavior)
            || VillagerRolePolicyCatalog.isGuardRole(roleId)) {
            return VillagerScheduleKind.DAY_GUARD;
        }
        final String cues = String.join(
            " ",
            characterCues == null ? List.of() : characterCues
        ).toLowerCase(Locale.ROOT);
        if (cues.contains("night owl")
            || cues.contains("stays up late")
            || cues.contains("sleeps in")
            || cues.contains("late riser")) {
            return VillagerScheduleKind.NIGHT_OWL;
        }
        if (cues.contains("early riser")
            || cues.contains("up before dawn")
            || cues.contains("morning person")
            || cues.contains("wakes early")) {
            return VillagerScheduleKind.EARLY_RISER;
        }
        final int bucket = subjectId == null
            ? 5
            : Math.floorMod(Long.hashCode(
                subjectId.getMostSignificantBits() ^ subjectId.getLeastSignificantBits()
            ), 10);
        if (bucket < 2) {
            return VillagerScheduleKind.EARLY_RISER;
        }
        if (bucket < 4) {
            return VillagerScheduleKind.NIGHT_OWL;
        }
        return VillagerScheduleKind.STANDARD;
    }

    /**
     * Reports whether a guard rhythm is on duty at a world time.
     *
     * @param kind rhythm
     * @param worldTime world time
     * @return true only for a guard rhythm inside its active window
     */
    public static boolean onGuardDuty(
        final VillagerScheduleKind kind,
        final long worldTime
    ) {
        return (kind == VillagerScheduleKind.DAY_GUARD
            || kind == VillagerScheduleKind.NIGHT_GUARD)
            && window(kind).isActive(worldTime);
    }

    /**
     * Alternates durable village guard coverage, starting with a night guard.
     *
     * @param guardIndex zero-based count of guards already in the village
     * @return the shift for the next guard
     */
    public static VillagerScheduleKind guardShiftForIndex(final int guardIndex) {
        return Math.floorMod(guardIndex, 2) == 0
            ? VillagerScheduleKind.NIGHT_GUARD
            : VillagerScheduleKind.DAY_GUARD;
    }

    /**
     * Describes a rhythm for dialogue or memory consumers.
     *
     * @param kind rhythm, null meaning {@link VillagerScheduleKind#STANDARD}
     * @return second-person description
     */
    public static String description(final VillagerScheduleKind kind) {
        final VillagerScheduleKind selected = kind == null
            ? VillagerScheduleKind.STANDARD
            : kind;
        return switch (selected) {
            case STANDARD -> "You usually head home at dusk. If you are already safe inside, "
                + "you can keep talking until you are actually ready for bed later in the night.";
            case EARLY_RISER -> "You turn in earlier than most and rise before most villagers.";
            case NIGHT_OWL -> "You stay awake later, sleep in, and do not treat dusk alone as a "
                + "reason to end a conversation.";
            case DAY_GUARD -> "You are assigned to the day watch, head home at dusk, and sleep at "
                + "night after winding down.";
            case NIGHT_GUARD -> "You are assigned to the night watch, remain on duty through the "
                + "night, and sleep during the day.";
        };
    }

    private static String normalize(final String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
