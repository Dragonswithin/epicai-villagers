package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Owns feature reservations, recent itineraries, and bounded failed-destination cooldowns.
 *
 * <p>Every stop of a character's itinerary is reserved until the itinerary ends and is excluded
 * for every other character so independent residents do not pick the same destination; a failed
 * feature is excluded for its character for five minutes; the last six visits steer selection
 * toward unvisited features. Pure in-memory state.</p>
 */
final class VillagerFeatureVisitHistory {
    private static final int RECENT_FEATURE_LIMIT = 6;
    private static final int FAILED_FEATURE_LIMIT = 6;
    private static final long FAILED_FEATURE_COOLDOWN_TICKS = 20L * 60L * 5L;

    private final Map<ActorId, List<VillagerVillageFeatureCatalog.Feature>> reservations =
        new HashMap<>();
    private final Map<ActorId, ArrayDeque<String>> recentFeatureKeys = new HashMap<>();
    private final Map<ActorId, VillagerVillageFeatureKind> previousKinds = new HashMap<>();
    private final Map<ActorId, LinkedHashMap<String, Long>> failedFeatureUntilTicks =
        new HashMap<>();

    void reserve(final ActorId actorId, final List<VillagerVillageFeatureCatalog.Feature> stops) {
        if (stops != null && !stops.isEmpty()) {
            this.reservations.put(actorId, List.copyOf(stops));
        }
    }

    void release(final ActorId actorId) {
        this.reservations.remove(actorId);
    }

    Set<String> reservedKeys() {
        final LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (List<VillagerVillageFeatureCatalog.Feature> stops : this.reservations.values()) {
            stops.forEach(feature -> keys.add(feature.key()));
        }
        return Set.copyOf(keys);
    }

    Set<String> unavailableKeys(final ActorId actorId, final long currentTick) {
        final LinkedHashSet<String> keys = new LinkedHashSet<>(this.reservedKeys());
        final LinkedHashMap<String, Long> failures = this.failedFeatureUntilTicks.get(actorId);
        if (failures == null) {
            return Set.copyOf(keys);
        }
        failures.entrySet().removeIf(entry -> currentTick >= entry.getValue());
        keys.addAll(failures.keySet());
        if (failures.isEmpty()) {
            this.failedFeatureUntilTicks.remove(actorId);
        }
        return Set.copyOf(keys);
    }

    Set<String> recentKeys(final ActorId actorId) {
        return Set.copyOf(this.recentFeatureKeys.getOrDefault(actorId, new ArrayDeque<>()));
    }

    VillagerVillageFeatureKind previousKind(final ActorId actorId) {
        return this.previousKinds.get(actorId);
    }

    void remember(final ActorId actorId, final VillagerVillageFeatureCatalog.Feature feature) {
        final ArrayDeque<String> recent = this.recentFeatureKeys.computeIfAbsent(
            actorId,
            ignored -> new ArrayDeque<>()
        );
        recent.remove(feature.key());
        recent.addLast(feature.key());
        while (recent.size() > RECENT_FEATURE_LIMIT) {
            recent.removeFirst();
        }
        this.previousKinds.put(actorId, feature.kind());
        final LinkedHashMap<String, Long> failures = this.failedFeatureUntilTicks.get(actorId);
        if (failures != null) {
            failures.remove(feature.key());
            if (failures.isEmpty()) {
                this.failedFeatureUntilTicks.remove(actorId);
            }
        }
    }

    void rememberFailure(
        final ActorId actorId,
        final VillagerVillageFeatureCatalog.Feature feature,
        final long currentTick
    ) {
        final LinkedHashMap<String, Long> failures = this.failedFeatureUntilTicks
            .computeIfAbsent(actorId, ignored -> new LinkedHashMap<>());
        failures.remove(feature.key());
        failures.put(feature.key(), currentTick + FAILED_FEATURE_COOLDOWN_TICKS);
        while (failures.size() > FAILED_FEATURE_LIMIT) {
            failures.remove(failures.keySet().iterator().next());
        }
    }

    void clear() {
        this.reservations.clear();
        this.recentFeatureKeys.clear();
        this.previousKinds.clear();
        this.failedFeatureUntilTicks.clear();
    }
}
