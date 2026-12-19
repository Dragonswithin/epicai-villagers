package ai.epic.villagers.runtime;

import ai.epic.core.api.navigation.NavigationRequestId;
import java.util.List;
import java.util.Objects;

/**
 * Retains the bounded lifecycle state of one Villagers-owned itinerary through village features.
 *
 * <p>The itinerary is one Core request walking its stops in order; arrival is observed only at
 * the last stop, after which Villagers times the final pause itself. The deadline bounds the
 * walk before that arrival and is pushed back while Core has the request suspended for a
 * reflex episode, so a resident that fled a zombie is not charged for the flight.</p>
 *
 * @param requestId Core navigation request walking the stops
 * @param stops the reserved features in visiting order, one or more
 * @param startedTick tick the request was accepted
 * @param deadlineTick tick by which the last stop must be reached
 * @param arrivedTick tick arrival at the last stop was observed, or {@code -1} before arrival
 */
record VillagerFeatureRoamState(
    NavigationRequestId requestId,
    List<VillagerVillageFeatureCatalog.Feature> stops,
    long startedTick,
    long deadlineTick,
    long arrivedTick
) {
    VillagerFeatureRoamState {
        Objects.requireNonNull(requestId, "requestId");
        stops = List.copyOf(stops);
        if (stops.isEmpty()) {
            throw new IllegalArgumentException("An itinerary needs at least one stop.");
        }
    }

    boolean arrived() {
        return this.arrivedTick >= 0L;
    }

    boolean timedOut(final long currentTick) {
        return !this.arrived() && currentTick >= this.deadlineTick;
    }

    VillagerFeatureRoamState withArrival(final long tick) {
        return new VillagerFeatureRoamState(
            this.requestId, this.stops, this.startedTick, this.deadlineTick, tick
        );
    }

    VillagerFeatureRoamState postponedBy(final long ticks) {
        return ticks <= 0L || this.arrived() ? this : new VillagerFeatureRoamState(
            this.requestId, this.stops, this.startedTick, this.deadlineTick + ticks, this.arrivedTick
        );
    }
}
