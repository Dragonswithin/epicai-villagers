package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Shared per-village catalog of semantic features with resolved stand points.
 *
 * <p>Sightings are aggregated per village key, revalidated against the loaded world through the
 * {@link StandpointResolver} whenever they are selected, and forgotten after
 * {@link #FEATURE_MEMORY_TICKS} without a fresh sighting. Selection is role-aware, avoids a
 * character's recent itinerary and the features other characters have reserved, and rotates
 * away from the kind just visited. A single synchronous roam itinerary resolves its current
 * standpoints once, then ranks that immutable set for each attempted stop. Patrol waypoints are the same features ordered as a
 * nearest-neighbour tour, and {@link #nearest} names the closest feature of one kind, such as
 * the storage a farmer carries its harvest to. A work-kind read resolves only the requested
 * features. A remembered storage focus may be unreadable or have no current approach. Stock readers
 * keep its coordinates until its loaded block is gone or the original sighting expires. With the native
 * resolver, a stock read validates only the focus material. Custom resolvers retain their own full check. A report
 * lists the same stock locations through {@link #standingStorage}, which forgets nothing. Movement
 * receives only newly resolved stand points. Full selection still resolves all kinds; catalogued counts finish any deferred
 * validity checks before reporting. The routine roam summary can also count already retained
 * entries while {@link VillagerCatalogUpkeep} services the deferred checks. All world reads and catalog updates are server-thread only.</p>
 */
public final class VillagerVillageFeatureCatalog {
    /** How long a feature no resident could reach is passed over by {@link #nearest}. */
    static final java.time.Duration UNREACHABLE_COOLDOWN = java.time.Duration.ofMinutes(10);
    /** The longest a feature is passed over, however often no resident reached it. */
    static final java.time.Duration UNREACHABLE_COOLDOWN_LIMIT = java.time.Duration.ofHours(4);
    /** Feature cooldowns use the world-scoped sighting identity. */
    private final Map<String, java.time.Instant> unreachableUntil = new java.util.HashMap<>();
    /** How often each feature was not reached since the process started; each miss doubles its wait. */
    private final Map<String, Integer> unreachableCount = new java.util.HashMap<>();
    static final long FEATURE_MEMORY_TICKS = 12_000L;

    /** Resolves a feature focus block to a stand point, or null when it is no longer valid. */
    @FunctionalInterface
    public interface StandpointResolver {
        Location resolve(VillagerVillageFeatureKind kind, World world, int x, int y, int z);
    }

    /**
     * One catalogued feature.
     *
     * @param kind feature kind
     * @param key stable sighting key
     * @param worldId world holding the focus block
     * @param x focus block X
     * @param y focus block Y
     * @param z focus block Z
     * @param target resolved stand point
     * @param observedTick tick of the latest sighting
     */
    public record Feature(
        VillagerVillageFeatureKind kind,
        String key,
        UUID worldId,
        int x,
        int y,
        int z,
        Location target,
        long observedTick
    ) {
        /** Defensively clones the stand point. */
        public Feature {
            target = target.clone();
        }

        /** @return a copy of the stand point */
        @Override
        public Location target() {
            return this.target.clone();
        }
    }

    /** Remembered storage block without a navigation decision. */
    record StorageBlock(UUID worldId, int x, int y, int z) {}

    @FunctionalInterface
    interface CommunalStorage { boolean permits(UUID world, int x, int y, int z); }
    private CommunalStorage communalStorage = (world, x, y, z) -> true;

    /** Character containers and their possible double-chest neighbours never become shared supplies. */
    void communalStorage(CommunalStorage admission) {
        this.communalStorage = java.util.Objects.requireNonNull(admission);
    }

    private boolean communal(Feature feature) {
        return feature.kind() != VillagerVillageFeatureKind.STORAGE
            || this.communalStorage.permits(feature.worldId(), feature.x(), feature.y(), feature.z());
    }

    /** Storage coordinates and the result of a current approach check. */
    record StorageSite(UUID worldId, int x, int y, int z, boolean walkable) {}

    private static final List<VillagerVillageFeatureKind> DEFAULT_ORDER = List.of(
        VillagerVillageFeatureKind.MEETING_WELL,
        VillagerVillageFeatureKind.WORKSTATION,
        VillagerVillageFeatureKind.STORAGE,
        VillagerVillageFeatureKind.HOMESTEAD
    );

    private final StandpointResolver resolver;
    /** Insertion order gives callers a stable tie-break. A scoped read defers upkeep of the other kinds. */
    private static final class VillageFeatures {
        final Map<String, Feature> known = new LinkedHashMap<>();
        VillagerVillageFeatureKind lastScopedKind;
    }

    private final Map<String, VillageFeatures> featuresByVillage = new LinkedHashMap<>();

    /**
     * Creates the catalog.
     *
     * @param resolver loaded-world stand point validation
     */
    public VillagerVillageFeatureCatalog(final StandpointResolver resolver) {
        this.resolver = java.util.Objects.requireNonNull(resolver, "resolver");
    }

    /**
     * Records sightings for one village and prunes stale features everywhere.
     *
     * @param villageKey stable village cluster key
     * @param world loaded world the sightings were made in
     * @param sightings observed feature blocks
     * @param currentTick server tick of the observation
     */
    public void observe(
        final String villageKey,
        final World world,
        final List<VillagerFeatureSighting> sightings,
        final long currentTick
    ) {
        this.prune(currentTick);
        if (villageKey == null || world == null) {
            return;
        }
        final VillageFeatures village = this.featuresByVillage
            .computeIfAbsent(villageKey, ignored -> new VillageFeatures());
        for (VillagerFeatureSighting sighting : sightings) {
            if (!sighting.worldId().equals(world.getUID())) {
                continue;
            }
            if (sighting.kind() == VillagerVillageFeatureKind.STORAGE
                && !this.communalStorage.permits(sighting.worldId(), sighting.x(), sighting.y(), sighting.z())) continue;
            final Location target = this.resolver.resolve(
                sighting.kind(), world, sighting.x(), sighting.y(), sighting.z()
            );
            if (target == null) {
                continue;
            }
            village.known.put(sighting.key(), new Feature(
                sighting.kind(), sighting.key(), sighting.worldId(), sighting.x(), sighting.y(),
                sighting.z(), target, currentTick
            ));
        }
    }

    /**
     * Selects the next distinct feature for a character.
     *
     * @param villageKey village cluster key
     * @param actorId character selecting
     * @param professionId character's profession for role-aware ordering
     * @param unavailable feature keys reserved by others or on failure cooldown
     * @param recentlyVisited feature keys in the character's recent itinerary
     * @param previousKind kind of the last visit, or null
     * @param sequence rotating selector seed
     * @return a feature or null when the village has no selectable feature
     */
    public Feature select(
        final String villageKey,
        final ActorId actorId,
        final String professionId,
        final Set<String> unavailable,
        final Set<String> recentlyVisited,
        final VillagerVillageFeatureKind previousKind,
        final long sequence
    ) {
        return select(resolvedForSelection(villageKey), actorId, professionId,
            unavailable, recentlyVisited, previousKind, sequence);
    }

    /** Resolves the current loaded standpoints for one synchronous itinerary decision. */
    List<Feature> resolvedForSelection(String villageKey) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        return village == null ? List.of() : List.copyOf(this.validFeatures(village, null));
    }

    /** Ranks an already validated same-decision snapshot using the caller's current exclusions and sequence. */
    static Feature select(
        final List<Feature> valid,
        final ActorId actorId,
        final String professionId,
        final Set<String> unavailable,
        final Set<String> recentlyVisited,
        final VillagerVillageFeatureKind previousKind,
        final long sequence
    ) {
        List<Feature> candidates = valid.stream()
            .filter(feature -> !unavailable.contains(feature.key()))
            .filter(feature -> !recentlyVisited.contains(feature.key()))
            .toList();
        if (candidates.isEmpty()) {
            candidates = valid.stream()
                .filter(feature -> !unavailable.contains(feature.key()))
                .toList();
        }
        if (candidates.isEmpty()) {
            return null;
        }
        final EnumMap<VillagerVillageFeatureKind, List<Feature>> byKind =
            new EnumMap<>(VillagerVillageFeatureKind.class);
        for (Feature feature : candidates) {
            byKind.computeIfAbsent(feature.kind(), ignored -> new ArrayList<>()).add(feature);
        }
        byKind.values().forEach(features -> features.sort(Comparator.comparing(Feature::key)));
        final List<VillagerVillageFeatureKind> kinds = orderedKinds(
            professionId, byKind.keySet(), previousKind
        );
        final int selector = actorId.toString().hashCode() + Long.hashCode(sequence);
        final List<Feature> selected = byKind.get(kinds.get(Math.floorMod(selector, kinds.size())));
        return selected.get(Math.floorMod(selector / 31, selected.size()));
    }

    /**
     * Orders the village's valid features a guard may post at as a nearest-neighbour tour from a
     * start point. Homesteads are left out: a guard does not patrol through residents' homes, where
     * a post can stand on a bed behind a closed door.
     *
     * @param villageKey village cluster key
     * @param from start position, or null to start from the first feature
     * @param limit maximum waypoints
     * @param postable which stand points lie where the guard may post, such as inside the area it
     *     defends
     * @return distinct stand points, possibly empty
     */
    public List<Location> patrolWaypoints(
        final String villageKey,
        final Location from,
        final int limit,
        final java.util.function.Predicate<Location> postable
    ) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        if (village == null || village.known.isEmpty() || limit < 1) {
            return List.of();
        }
        final List<Feature> remaining = new ArrayList<>(this.validFeatures(village, null));
        remaining.removeIf(feature -> feature.kind() == VillagerVillageFeatureKind.HOMESTEAD
            || !postable.test(feature.target()));
        remaining.sort(Comparator.comparing(Feature::key));
        final List<Location> tour = new ArrayList<>();
        Location cursor = from;
        while (!remaining.isEmpty() && tour.size() < limit) {
            Feature next = remaining.getFirst();
            if (cursor != null) {
                double best = Double.MAX_VALUE;
                for (Feature feature : remaining) {
                    final double distance = horizontalDistanceSquared(cursor, feature.target());
                    if (distance < best) {
                        best = distance;
                        next = feature;
                    }
                }
            }
            remaining.remove(next);
            final Location target = next.target();
            if (tour.stream().noneMatch(point -> sameBlock(point, target))) {
                tour.add(target);
            }
            cursor = target;
        }
        return List.copyOf(tour);
    }

    /**
     * Finds the valid feature of one kind nearest a point, counting height as well (live 2026-10-28:
     * a chest 98 blocks under the taiga village ranked nearest by horizontal distance, and every
     * forester deposit walking down to it timed out).
     *
     * @param villageKey village cluster key
     * @param kind feature kind
     * @param from point to measure from
     * @return the nearest feature, or empty when the village has none of that kind
     */
    public Optional<Feature> nearest(
        final String villageKey,
        final VillagerVillageFeatureKind kind,
        final Location from
    ) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        if (village == null || village.known.isEmpty()) {
            return Optional.empty();
        }
        final java.time.Instant now = java.time.Instant.now();
        this.unreachableUntil.values().removeIf(until -> !until.isAfter(now));
        return this.validFeatures(village, null).stream()
            .filter(feature -> feature.kind() == kind)
            .filter(feature -> !this.unreachableUntil.containsKey(feature.key()))
            .min(Comparator.comparingDouble(feature -> from.distanceSquared(feature.target())));
    }

    /**
     * Passes a feature over in {@link #nearest} after a resident could not reach it: for
     * {@link #UNREACHABLE_COOLDOWN} the first time, twice as long each further time, at most
     * {@link #UNREACHABLE_COOLDOWN_LIMIT} (live 2026-10-28: a chest in a two-cell hut kept a forester
     * walking for 20 minutes, every later deposit chose it again, and a fixed ten-minute wait kept
     * sending deposits from far trees to the same chest behind a closed door).
     *
     * @param feature the feature no resident reached
     */
    public void unreachable(final Feature feature) {
        final String key = feature.key();
        final int misses = this.unreachableCount.merge(key, 1, Integer::sum);
        final java.time.Duration wait = UNREACHABLE_COOLDOWN.multipliedBy(1L << Math.min(misses - 1, 10));
        this.unreachableUntil.put(key, java.time.Instant.now().plus(
            wait.compareTo(UNREACHABLE_COOLDOWN_LIMIT) > 0 ? UNREACHABLE_COOLDOWN_LIMIT : wait));
    }

    /**
     * Reports whether a feature is on its {@link #unreachable} cooldown.
     *
     * @param feature a feature
     * @return true while no resident should be sent to it
     */
    public boolean passedOver(final Feature feature) {
        final java.time.Instant until = this.unreachableUntil.get(feature.key());
        return until != null && until.isAfter(java.time.Instant.now());
    }

    /**
     * Lists one village's valid features of one kind.
     *
     * @param villageKey village cluster key
     * @param kind feature kind
     * @return currently valid features of this kind in original sighting order
     */
    public List<Feature> features(final String villageKey, final VillagerVillageFeatureKind kind) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        if (village == null || village.known.isEmpty()) {
            return List.of();
        }
        final List<Feature> current = this.validFeatures(village, kind);
        return kind == null ? List.of() : current;
    }

    /** Returns remembered storage coordinates in sighting order, including those with no current route. */
    List<StorageSite> storageSites(final String villageKey) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        if (village == null || village.known.isEmpty()) return List.of();
        village.lastScopedKind = VillagerVillageFeatureKind.STORAGE;
        final List<StorageSite> storage = new ArrayList<>();
        for (Feature feature : List.copyOf(village.known.values())) {
            if (feature.kind() != VillagerVillageFeatureKind.STORAGE) continue;
            final boolean walkable = this.refresh(village, feature) != null;
            if (walkable || village.known.containsKey(feature.key())) {
                storage.add(new StorageSite(feature.worldId(), feature.x(), feature.y(), feature.z(), walkable));
            }
        }
        return List.copyOf(storage);
    }

    /** Enumerates stock locations in sighting order. An unloaded focus remains until it can be verified or expires. */
    List<StorageBlock> storageBlocks(final String villageKey) {
        // A custom resolver may accept a focus that the native material policy would reject.
        if (!(this.resolver instanceof VillagerFeatureStandpointResolver)) {
            return this.storageSites(villageKey).stream()
                .map(site -> new StorageBlock(site.worldId(), site.x(), site.y(), site.z())).toList();
        }
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        if (village == null || village.known.isEmpty()) return List.of();
        village.lastScopedKind = VillagerVillageFeatureKind.STORAGE;
        final List<StorageBlock> storage = new ArrayList<>();
        final var entries = village.known.values().iterator();
        while (entries.hasNext()) {
            final Feature feature = entries.next();
            if (feature.kind() != VillagerVillageFeatureKind.STORAGE) continue;
            if (!this.stands(feature)) { entries.remove(); continue; }
            storage.add(new StorageBlock(feature.worldId(), feature.x(), feature.y(), feature.z()));
        }
        return List.copyOf(storage);
    }

    /**
     * Lists the stock locations {@link #storageBlocks} would, in the same order, and leaves the catalog as it is: one that
     * is gone is passed over and not forgotten here. For reports, which must leave no trace.
     */
    List<StorageBlock> standingStorage(final String villageKey) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        return village == null ? List.of() : village.known.values().stream()
            .filter(feature -> feature.kind() == VillagerVillageFeatureKind.STORAGE && this.stands(feature))
            .map(feature -> new StorageBlock(feature.worldId(), feature.x(), feature.y(), feature.z())).toList();
    }

    /** Whether a storage focus is still shared and, where its chunk is loaded, still storage. An unloaded one counts as standing. */
    private boolean stands(final Feature feature) {
        if (!this.communal(feature)) return false;
        final World world = feature.target.getWorld();
        return world == null || !world.isChunkLoaded(feature.x() >> 4, feature.z() >> 4)
            || VillagerFeatureStandpointResolver.validFocus(feature.kind(),
                world.getBlockAt(feature.x(), feature.y(), feature.z()).getType())
            || !(this.resolver instanceof VillagerFeatureStandpointResolver)
                && this.resolver.resolve(feature.kind(), world, feature.x(), feature.y(), feature.z()) != null;
    }

    /**
     * Counts one village's catalogued features.
     *
     * @param villageKey village cluster key
     * @return features catalogued for that village
     */
    public int featureCount(final String villageKey) {
        final VillageFeatures village = this.featuresByVillage.get(villageKey);
        return village == null ? 0 : this.cataloguedCount(village);
    }

    /** @return features currently catalogued across every village */
    public int featureCount() {
        return this.featuresByVillage.values().stream().mapToInt(this::cataloguedCount).sum();
    }

    /** Stable catalog insertion order, including a remembered village between full sightings. */
    List<String> retainedVillages() {
        return List.copyOf(this.featuresByVillage.keySet());
    }

    /** Current in-memory count for an unpublished roam summary. No physical standpoint is inferred. */
    int retainedCount() {
        return this.featuresByVillage.values().stream().mapToInt(village -> village.known.size()).sum();
    }

    /** Forgets every feature. */
    public void clear() {
        this.featuresByVillage.clear();
    }

    private List<Feature> validFeatures(final VillageFeatures village, final VillagerVillageFeatureKind kind) {
        village.lastScopedKind = kind;
        final ArrayList<Feature> valid = new ArrayList<>();
        for (Feature feature : List.copyOf(village.known.values())) {
            if (kind != null && feature.kind() != kind) continue;
            final Feature updated = this.refresh(village, feature);
            if (updated != null) valid.add(updated);
        }
        return List.copyOf(valid);
    }

    private int cataloguedCount(final VillageFeatures village) {
        final VillagerVillageFeatureKind alreadyChecked = village.lastScopedKind;
        if (alreadyChecked != null) {
            for (Feature feature : List.copyOf(village.known.values())) {
                if (feature.kind() != alreadyChecked) this.refresh(village, feature);
            }
            village.lastScopedKind = null;
        }
        return village.known.size();
    }

    private Feature refresh(final VillageFeatures village, final Feature feature) {
        if (!this.communal(feature)) { village.known.remove(feature.key()); return null; }
        final World world = feature.target.getWorld();
        final boolean storage = feature.kind() == VillagerVillageFeatureKind.STORAGE;
        if (storage && (world == null || !world.isChunkLoaded(feature.x() >> 4, feature.z() >> 4))) {
            return null;
        }
        final Location target = this.resolver.resolve(feature.kind(), world, feature.x(), feature.y(), feature.z());
        if (target == null) {
            if (!storage || !VillagerFeatureStandpointResolver.validFocus(feature.kind(),
                    world.getBlockAt(feature.x(), feature.y(), feature.z()).getType())) {
                village.known.remove(feature.key());
            }
            return null;
        }
        final Feature updated = new Feature(
            feature.kind(), feature.key(), feature.worldId(), feature.x(), feature.y(), feature.z(),
            target, feature.observedTick()
        );
        village.known.put(feature.key(), updated);
        return updated;
    }

    private void prune(final long currentTick) {
        for (VillageFeatures village : this.featuresByVillage.values()) {
            village.known.values().removeIf(feature ->
                currentTick - feature.observedTick() > FEATURE_MEMORY_TICKS
            );
        }
        this.featuresByVillage.values().removeIf(village -> village.known.isEmpty());
    }

    private static List<VillagerVillageFeatureKind> orderedKinds(
        final String professionId,
        final Set<VillagerVillageFeatureKind> available,
        final VillagerVillageFeatureKind previous
    ) {
        final LinkedHashSet<VillagerVillageFeatureKind> order =
            new LinkedHashSet<>(roleOrder(professionId));
        order.addAll(DEFAULT_ORDER);
        order.removeIf(kind -> !available.contains(kind));
        if (order.size() > 1) {
            order.remove(previous);
        }
        return List.copyOf(order);
    }

    private static List<VillagerVillageFeatureKind> roleOrder(final String professionId) {
        final String role = professionId == null ? "" : professionId;
        if (role.equals("carpenter") || role.equals("blacksmith")
            || role.equals("stone_mason") || role.equals("weaver")
            || role.equals("baker") || role.equals("potter")) {
            return List.of(
                VillagerVillageFeatureKind.WORKSTATION,
                VillagerVillageFeatureKind.STORAGE
            );
        }
        if (role.equals("fisherman") || role.equals("merchant") || role.equals("innkeeper")) {
            return List.of(
                VillagerVillageFeatureKind.STORAGE,
                VillagerVillageFeatureKind.MEETING_WELL
            );
        }
        if (role.equals("priest") || role.equals("reeve")) {
            return List.of(VillagerVillageFeatureKind.MEETING_WELL);
        }
        return DEFAULT_ORDER;
    }

    private static boolean sameBlock(final Location left, final Location right) {
        return left.getBlockX() == right.getBlockX()
            && left.getBlockY() == right.getBlockY()
            && left.getBlockZ() == right.getBlockZ();
    }

    private static double horizontalDistanceSquared(final Location left, final Location right) {
        final double dx = left.getX() - right.getX();
        final double dz = left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }
}
