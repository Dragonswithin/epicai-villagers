package ai.epic.villagers.population;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Says why a pending replacement has not come yet: which of {@link VillagerReplacementCoordinator}'s rules hold it, the
 * value each was read at and what would satisfy it.
 *
 * <p>The first rules are read now, from the recorded debt, the parking state and the world's clock: residents are
 * parked, the {@link VillagerReplacementCoordinator#DEATH_COOLDOWN_MILLIS} after a death run, the bed's world is not
 * loaded, or it is not dawn ({@link VillagerNightlyReplacementAdmission}). The last one is the refusal the coordinator
 * recorded when it last tried the bed this runtime; it is said as such, since the bed is not looked at again here and
 * the reason may have cleared. A pure reading of its inputs: it admits nothing, reads no block and loads no chunk.</p>
 */
public final class VillagerReplacementWaits {
    private record Refusal(String rule, String satisfiedBy) {
    }

    /** What each recorded refusal means and what ends it, by the code {@link VillagerReplacementCoordinator} gives it. */
    private static final Map<String, Refusal> REFUSALS = Map.ofEntries(
        Map.entry("world_unavailable", new Refusal("The bed's world must be loaded.", "the world loads")),
        Map.entry("replacement_bed_missing", new Refusal("A bed must stand at the resident's bed place.", "a bed stands at that block again")),
        Map.entry("replacement_house_open", new Refusal("Nobody is brought to a house that stands open with recorded blocks gone.",
            "its house is mended, or the village gets a closed building to take it in")),
        Map.entry("dead_actor_removal_failed", new Refusal("Core must first remove the dead body's actor.", "Core removes that actor")),
        Map.entry("deceased_actor_live", new Refusal("The replaced resident must have no living body.", "that body is gone from Core")),
        Map.entry("put_back_ground_unavailable", new Refusal("One put back above a buried place needs dry ground to stand on there.",
            "the place has a dry stance")),
        Map.entry("put_back_place_claimed", new Refusal("No resident is put at a player's respawn point.", "that player's respawn point moves")),
        Map.entry("bed_owner_conflict", new Refusal("One resident at a time may hold a bed.", "the other owner leaves the bed in Core")),
        Map.entry("replacement_hostile_near_bed", new Refusal(
            "No hostile mob may be within 16 blocks of the bed that sees it or can walk to it.", "the mob is gone at a dawn")),
        Map.entry("replacement_hostile_read_unavailable", new Refusal("Core must be able to look for hostile mobs near the bed.",
            "Core answers that read at a dawn")),
        Map.entry("replacement_raid_in_village", new Refusal("Nobody is brought into a village during a raid.", "the raid ends")),
        Map.entry("replacement_footprint_unavailable", new Refusal("Core must prepare the area around the bed.",
            "Core prepares it at a later try")),
        Map.entry("replacement_chunk_unloaded", new Refusal("A bed in an unloaded chunk is read only at the village's dawn.",
            "the next dawn, or somebody loads the chunk")),
        Map.entry("replacement_village_empty", new Refusal("Nobody is sent to an unloaded bed of a village with nobody living.",
            "a player loads the bed's chunk")),
        Map.entry("replacement_bed_unread", new Refusal("Core must have read the bed before a body is asked for there.",
            "Core reads the bed, or a player loads its chunk")),
        Map.entry("replacement_bed_read_refused", new Refusal("Core must accept the read of the unloaded bed.", "Core accepts that read")),
        Map.entry("replacement_night_admission_spent", new Refusal("Each village gets one replacement attempt a night.", "the next dawn")),
        Map.entry("replacement_village_alarmed", new Refusal("Nobody is brought into a village under alarm or in the dark.",
            "the alarm is over at a dawn")),
        Map.entry("replacement_unsafe_place", new Refusal("Nobody is brought near a place where a mob killed a resident.",
            "a resident sees the place clear, or the second dawn after that death")),
        Map.entry("replacement_persistence_failed", new Refusal("The attempt must be saved before Core is asked for a body.",
            "the database accepts the write")),
        Map.entry("roster_persistence_failed", new Refusal("The new resident must be saved in the roster.", "the database accepts the write"))
    );

    /**
     * What the rules are read against.
     *
     * @param parking whether residents are parked
     * @param nowMillis the time now, in milliseconds since the epoch
     * @param worldFullTime the full time of the bed's world in ticks, empty when that world is not loaded
     */
    public record Facts(VillagerResidentParking.State parking, long nowMillis, OptionalLong worldFullTime) {
        /** Validates the parts. */
        public Facts {
            Objects.requireNonNull(parking, "parking");
            Objects.requireNonNull(worldFullTime, "worldFullTime");
        }
    }

    private VillagerReplacementWaits() {
    }

    /**
     * Reads what holds one replacement.
     *
     * @param pending the replacement still owed
     * @param facts what the rules are read against
     * @return the rules that hold it, those read now first; empty when none is known, so the next pass may try it
     */
    public static List<VillagerWait> of(final VillagerPopulationStatus.Pending pending, final Facts facts) {
        final List<VillagerWait> waits = new ArrayList<>();
        if (facts.parking() != VillagerResidentParking.State.ACTIVE) {
            waits.add(new VillagerWait("No replacement is tried while residents are parked.",
                "parking is " + facts.parking().name().toLowerCase(java.util.Locale.ROOT),
                facts.parking() == VillagerResidentParking.State.PARKED ? "an operator runs /epicaivillagers unpark" : "the restore ends"));
        }
        final long left = pending.debt().eligibleAtMillis() - facts.nowMillis();
        if (left > 0L) {
            waits.add(new VillagerWait("A death's replacement waits " + VillagerReplacementCoordinator.DEATH_COOLDOWN_MILLIS / 1_000L + " s.",
                (left + 999L) / 1_000L + " s are left", "that time passes, at " + Instant.ofEpochMilli(pending.debt().eligibleAtMillis())));
        }
        if (facts.worldFullTime().isEmpty()) {
            waits.add(new VillagerWait("The bed's world must be loaded.",
                "world " + pending.debt().owner().worldUuid() + " is not loaded", "the world loads"));
        } else if (!VillagerNightlyReplacementAdmission.dawn(facts.worldFullTime().getAsLong())) {
            final long time = Math.floorMod(facts.worldFullTime().getAsLong(), (long) VillagerNightlyReplacementAdmission.TICKS_PER_DAY);
            waits.add(new VillagerWait("Replacements come at dawn only, one attempt a village each night: from "
                + VillagerNightlyReplacementAdmission.DAWN_START_TICKS + " to " + VillagerNightlyReplacementAdmission.DAWN_END_TICKS
                + " ticks of the day.", "the time of day is " + time + " ticks",
                "the world's clock reaches dawn, in " + (VillagerNightlyReplacementAdmission.DAWN_START_TICKS - time) + " ticks"));
        }
        pending.lastRefusal().ifPresent(signature -> waits.add(refused(signature)));
        return List.copyOf(waits);
    }

    /** The refusal last recorded for the bed, which {@link VillagerReplacementCoordinator#lastAdmissionRefusal} joins as code:message. */
    private static VillagerWait refused(final String signature) {
        final int colon = signature.indexOf(':');
        final String code = colon < 0 ? signature : signature.substring(0, colon);
        final Refusal known = REFUSALS.get(code);
        final String saw = "at its last try: " + signature + " (it may have cleared since)";
        return known == null
            ? new VillagerWait("Core or Villagers refused the last try.", saw, "not known here; the code names the refusal")
            : new VillagerWait(known.rule(), saw, known.satisfiedBy());
    }
}
