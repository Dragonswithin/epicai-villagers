package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Pure awake-village intent, independent of Core's still-unpublished natural-spawn execution contract.
 * One position represents one player-equivalent village influence for every native category a
 * player would affect; Core keeps the server's configured caps, range, rules and despawning.
 * Owns stop gating and canonical full membership only: no actor, mob, count, rate, epoch, clock,
 * loading, spawn or despawn operation. Runtime wiring waits for Core's supported service.
 */
final class VillagerNaturalSpawnAreaIntent {
    enum Reason { DISABLED, PARKED, RESTING, CAPTURE_INCOMPLETE, NO_VILLAGES, AWAKE_AREAS }

    /** A caller-chosen village reference and its roster-derived mean; never a mob or footprint request. */
    record Area(String reference, WorldPosition anchor) {
        Area {
            Objects.requireNonNull(reference,"reference");
            Objects.requireNonNull(anchor,"anchor");
            if (reference.isBlank()) { throw new IllegalArgumentException("a village reference must not be blank"); }
        }
    }

    /** Full current requested membership, not a Core acceptance, spawn opportunity or active lease. */
    record Intent(Reason reason, List<Area> areas) {
        Intent {
            Objects.requireNonNull(reason,"reason");
            areas=List.copyOf(areas);
            if ((reason==Reason.AWAKE_AREAS) != !areas.isEmpty()) {
                throw new IllegalArgumentException("only awake-area intent may contain areas");
            }
        }
        boolean withdraw() { return this.reason!=Reason.AWAKE_AREAS; }
    }

    private VillagerNaturalSpawnAreaIntent() { }

    /**
     * Builds a replacement from one capture. The deferred snapshot is never read while stopped;
     * the eventual main-thread caller supplies one actual world-UUID/mean-centre anchor per village.
     * A later wake starts from its current snapshot, with no memory of missed opportunity.
     */
    static Intent project(final boolean enabled, final boolean parked, final boolean resting,
        final boolean captureComplete, final Supplier<Map<String,WorldPosition>> villageMeans) {
        Objects.requireNonNull(villageMeans,"villageMeans");
        if (!enabled) { return stopped(Reason.DISABLED); }
        if (parked) { return stopped(Reason.PARKED); }
        if (resting) { return stopped(Reason.RESTING); }
        if (!captureComplete) { return stopped(Reason.CAPTURE_INCOMPLETE); }
        final List<Area> areas=Map.copyOf(villageMeans.get()).entrySet().stream()
            .sorted(Map.Entry.comparingByKey()).map(entry -> new Area(entry.getKey(),entry.getValue())).toList();
        return areas.isEmpty() ? stopped(Reason.NO_VILLAGES) : new Intent(Reason.AWAKE_AREAS,areas);
    }

    private static Intent stopped(final Reason reason) { return new Intent(reason,List.of()); }
}
