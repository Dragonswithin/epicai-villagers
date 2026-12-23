package ai.epic.villagers.command;

import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerPopulationStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The lines of {@code /epicaivillagers status}: how many residents there are, how many replacements are pending and
 * whether residents are parked, then one line a pending replacement and one a resident still missing since an unpark.
 * {@link VillagerPopulationStatus} is the read, which the {@code status} and {@code replacements} operations of the AI
 * tools share; only the wording is decided here. {@code park status} ends with the same lines on the missing
 * ({@link #missing}). Pure.
 */
public final class VillagerStatusLines {
    private VillagerStatusLines() {
    }

    /**
     * @param status the population state
     * @return the lines to send, the counts first
     */
    public static List<String> of(final VillagerPopulationStatus status) {
        final List<String> lines = new ArrayList<>();
        lines.add("Village residents: " + status.residents() + "; pending replacements: " + status.pending().size()
            + "; parking: " + status.parking().name().toLowerCase(Locale.ROOT)
            + (status.restoring() > 0 ? " (" + status.restoring() + " restoring)" : "")
            + (status.missing().isEmpty() ? "" : "; missing since an unpark: " + status.missing().size()));
        for (VillagerPopulationStatus.Pending pending : status.pending()) {
            lines.add("- bed=" + pending.debt().bedSlotKey()
                + " role=" + pending.debt().owner().professionId()
                + " gender=" + pending.debt().owner().genderId()
                + " deceased=" + pending.debt().deceasedName()
                + " replacement=" + pending.debt().replacementName()
                + " started=" + pending.debt().provisioningStarted()
                + pending.lastRefusal().map(refusal -> " last_admission_refusal=" + refusal).orElse(""));
        }
        status.missing().forEach(missing -> lines.add(line(missing)));
        return List.copyOf(lines);
    }

    /**
     * Says who an unpark could not bring back yet and what becomes of them, for the end of {@code park status}.
     *
     * @param missing the residents still missing
     * @return the lines to send, none when nobody is missing
     */
    public static List<String> missing(final List<VillagerMissingResident> missing) {
        if (missing.isEmpty()) {
            return List.of();
        }
        final List<String> lines = new ArrayList<>();
        lines.add("Missing since an unpark: " + missing.size() + ". Each keeps its bed and is tried again while a player is online: where it "
            + "stood, and from try " + VillagerMissingResident.BED_FROM_TRY + " on, after about an hour, at its bed as well. "
            + "Make room at its place, or give its bed to a new character with recover.");
        missing.forEach(resident -> lines.add(line(resident)));
        return List.copyOf(lines);
    }

    private static String line(final VillagerMissingResident missing) {
        return "- missing=" + missing.resident().identityName()
            + " id=" + missing.resident().identityId()
            + " role=" + missing.resident().owner().professionId()
            + " bed=" + missing.resident().bedSlotKey()
            + " returns_to=" + missing.place().map(place -> place.worldKey() + " " + (int) Math.floor(place.x()) + ","
                + (int) Math.floor(place.y()) + "," + (int) Math.floor(place.z()) + (missing.atItsBed() ? " or its bed" : "")).orElse("its bed")
            + " why=" + missing.refusal()
            + " failed_tries=" + missing.failures()
            + " since=" + missing.since()
            + " next_try=" + (missing.trying() ? "under way" : missing.secondsToNextTry() == 0L ? "due"
                : "in " + missing.secondsToNextTry() + " s")
            + " goods=" + (missing.goodsKept() ? "kept" : "none");
    }
}
