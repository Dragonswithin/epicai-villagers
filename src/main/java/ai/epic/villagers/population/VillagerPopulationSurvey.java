package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorSummary;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Builds bounded active-village targets and the bed reservations Villagers already holds.
 *
 * <p>A bed is reserved by any Villagers owner key Core lists, any pending death debt, any resident
 * on the roster, and any pending capacity provision. Core keeps no bed claims of its own, so these
 * owner keys are the complete reservation. The roster counts by itself because a resident can be
 * without an actor for a while: an unpark could not bring it back yet ({@link VillagerParkedReturns}),
 * or Core lost it, as it once did a trader on the road. Targets are connected owner clusters plus
 * observed generated-village centers that no cluster already covers, filtered to centers with a
 * nearby player.</p>
 */
final class VillagerPopulationSurvey {
    private static final double TARGET_MERGE_RADIUS_BLOCKS = 96.0D;

    private final VillagerReplacementStateView replacements;
    private final VillagerPopulationCoordinator.VillageCenters observations;
    private final Function<UUID, World> worldResolver;
    private final Predicate<Location> activeCenter;

    VillagerPopulationSurvey(
        final VillagerReplacementStateView replacements,
        final VillagerPopulationCoordinator.VillageCenters observations,
        final Function<UUID, World> worldResolver,
        final Predicate<Location> activeCenter
    ) {
        this.replacements = java.util.Objects.requireNonNull(replacements, "replacements");
        this.observations = java.util.Objects.requireNonNull(observations, "observations");
        this.worldResolver = java.util.Objects.requireNonNull(worldResolver, "worldResolver");
        this.activeCenter = java.util.Objects.requireNonNull(activeCenter, "activeCenter");
    }

    /**
     * Collects every owner key reserving a bed: live actors, death debts, residents, pending provisions.
     *
     * @param actors Villagers-owned actor summaries from a complete listing
     * @param residents every resident on the roster, whether or not Core lists its actor
     * @param pending pending capacity provisions
     * @return distinct owners, first reservation per bed slot wins
     */
    List<VillageBedOwnerKey> villageOwners(
        final Collection<ActorSummary> actors,
        final Collection<VillagerResident> residents,
        final Collection<VillagerPopulationProvision> pending
    ) {
        final Map<String, VillageBedOwnerKey> owners = new LinkedHashMap<>();
        for (ActorSummary actor : actors) {
            VillageBedOwnerKey.parse(actor.ownerKey()).ifPresent(owner ->
                owners.putIfAbsent(owner.bedSlotKey(), owner)
            );
        }
        for (VillagerReplacementDebt debt : this.replacements.pendingDebts()) {
            owners.putIfAbsent(debt.bedSlotKey(), debt.owner());
        }
        for (VillagerResident resident : residents) {
            owners.putIfAbsent(resident.bedSlotKey(), resident.owner());
        }
        for (VillagerPopulationProvision intent : pending) {
            owners.putIfAbsent(intent.bedSlotKey(), intent.owner());
        }
        return List.copyOf(owners.values());
    }

    /**
     * Builds the villages worth reconciling this pass.
     *
     * @param owners every reserving owner key
     * @return targets with a nearby player, ordered by key
     */
    List<VillageTarget> activeTargets(final List<VillageBedOwnerKey> owners) {
        final List<VillageTarget> targets = new ArrayList<>();
        final Map<String, String> clusterKeys = VillagerVillageClusterSupport.clusterKeys(owners);
        final Map<String, List<VillageBedOwnerKey>> clusters = new LinkedHashMap<>();
        for (VillageBedOwnerKey owner : owners) {
            clusters.computeIfAbsent(
                clusterKeys.getOrDefault(owner.bedSlotKey(), owner.bedSlotKey()),
                ignored -> new ArrayList<>()
            ).add(owner);
        }
        for (Map.Entry<String, List<VillageBedOwnerKey>> cluster : clusters.entrySet()) {
            final World world = this.worldResolver.apply(cluster.getValue().getFirst().worldUuid());
            if (world != null) {
                targets.add(new VillageTarget(
                    cluster.getKey(),
                    world,
                    averageCenter(world, cluster.getValue()),
                    List.copyOf(cluster.getValue())
                ));
            }
        }
        for (Location observed : this.observations.centers()) {
            if (observed == null || observed.getWorld() == null || nearAny(observed, targets)) {
                continue;
            }
            targets.add(new VillageTarget(
                locationKey(observed),
                observed.getWorld(),
                observed.clone(),
                nearbyOwners(observed, owners)
            ));
        }
        return targets.stream()
            .filter(target -> this.activeCenter.test(target.center()))
            .sorted(Comparator.comparing(VillageTarget::key))
            .toList();
    }

    /**
     * Reduces owners to their bed-slot keys.
     *
     * @param owners reserving owners
     * @return reserved slot keys
     */
    static Set<String> reservedBedSlots(final Collection<VillageBedOwnerKey> owners) {
        final Set<String> reserved = new HashSet<>();
        owners.stream().map(VillageBedOwnerKey::bedSlotKey).forEach(reserved::add);
        return reserved;
    }

    static int reservedBedsIn(final List<Location> beds, final Set<String> reserved) {
        return (int) beds.stream()
            .map(VillagerPhysicalBedScanner::bedSlotKey)
            .filter(reserved::contains)
            .count();
    }

    private static Location averageCenter(
        final World world,
        final List<VillageBedOwnerKey> owners
    ) {
        double x = 0.0D;
        double y = 0.0D;
        double z = 0.0D;
        for (VillageBedOwnerKey owner : owners) {
            x += owner.bedX() + 0.5D;
            y += owner.bedY();
            z += owner.bedZ() + 0.5D;
        }
        return new Location(world, x / owners.size(), y / owners.size(), z / owners.size());
    }

    private static List<VillageBedOwnerKey> nearbyOwners(
        final Location center,
        final List<VillageBedOwnerKey> owners
    ) {
        return owners.stream()
            .filter(owner -> owner.worldUuid().equals(center.getWorld().getUID()))
            .filter(owner -> horizontalDistanceSquared(center, owner)
                <= TARGET_MERGE_RADIUS_BLOCKS * TARGET_MERGE_RADIUS_BLOCKS)
            .toList();
    }

    private static boolean nearAny(
        final Location observed,
        final List<VillageTarget> targets
    ) {
        return targets.stream().anyMatch(target ->
            target.world().getUID().equals(observed.getWorld().getUID())
                && horizontalDistanceSquared(observed, target.center())
                    <= TARGET_MERGE_RADIUS_BLOCKS * TARGET_MERGE_RADIUS_BLOCKS
        );
    }

    private static double horizontalDistanceSquared(
        final Location left,
        final Location right
    ) {
        final double dx = left.getX() - right.getX();
        final double dz = left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }

    private static double horizontalDistanceSquared(
        final Location left,
        final VillageBedOwnerKey right
    ) {
        final double dx = left.getX() - (right.bedX() + 0.5D);
        final double dz = left.getZ() - (right.bedZ() + 0.5D);
        return dx * dx + dz * dz;
    }

    private static String locationKey(final Location location) {
        return location.getWorld().getUID() + ":" + location.getBlockX() + ":"
            + location.getBlockY() + ":" + location.getBlockZ();
    }

    /**
     * One village to reconcile.
     *
     * @param key stable cluster or observation key
     * @param world loaded world
     * @param center village center used for bed discovery
     * @param roster owners already reserving beds in this village
     */
    record VillageTarget(
        String key,
        World world,
        Location center,
        List<VillageBedOwnerKey> roster
    ) {
    }
}
