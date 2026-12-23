package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Groups bed-slot owners whose beds lie within {@link #CLUSTER_LINK_BLOCKS} of one another into
 * one village, giving each a stable key and a shared center.
 *
 * <p>The link is the reach of a vanilla village: every village structure places its pieces within
 * 80 blocks of its start ({@code max_distance_from_center} in the 26.3 village structures), and a
 * savanna village's houses lie far apart (the test server's has a bed 75 blocks from its nearest neighbour).</p>
 *
 * <p>Clusters are connected components over bed positions, so a village is whatever beds chain
 * together. A bed's key is the one the {@link KeyMemory} kept for it, so a village keeps its key as beds join or leave
 * it and two villages that grow into each other keep their own ({@link VillagerVillageKeys}); a bed not yet kept takes
 * its nearest kept neighbour's, and a component with no kept bed, a new village, its smallest bed-slot key. The resident
 * roster's pass keeps every bed's key ({@link #recordClusterKeys}). A key names one group only: a kept village split in
 * two keeps its key in its larger half and the other half becomes a new village ({@link #unique}). A village's center is
 * the mean of its own beds. Pure computation over owner
 * keys but for the memory, which the plugin sets once at enable; the world is carried only to build centers.</p>
 */
public final class VillagerVillageClusterSupport {
    public static final double CLUSTER_LINK_BLOCKS = 80.0D;

    /** What each bed's village key was, kept across a run and a restart. */
    public interface KeyMemory {
        /** Keeps nothing: every village goes by its smallest bed key, as in tests. */
        KeyMemory NONE = new KeyMemory() {
            @Override
            public java.util.Optional<String> keyOf(final String bedSlotKey) {
                return java.util.Optional.empty();
            }

            @Override
            public void record(final Map<String, String> byBed) {
            }
        };

        /** @return the village key kept for a bed, empty for a bed not yet seen */
        java.util.Optional<String> keyOf(String bedSlotKey);

        /** @param byBed each bed's village key now, of which only new or changed ones are written */
        void record(Map<String, String> byBed);
    }

    private static volatile KeyMemory memory = KeyMemory.NONE;

    /** @param kept the memory every caller's keys come from; {@link KeyMemory#NONE} on disable */
    public static void keyMemory(final KeyMemory kept) {
        memory = java.util.Objects.requireNonNull(kept, "kept");
    }

    private VillagerVillageClusterSupport() {
    }

    /**
     * Resolves one shared center per village for each member: the mean of the beds that go by its key
     * ({@link #clusterKeys}), so two villages that grew into each other keep their own centers.
     *
     * @param members residents with their owner keys and loaded worlds
     * @return center per actor; members of one village share equal centers
     */
    public static Map<ActorId, Location> centers(final List<Member> members) {
        final Map<String, String> keys = clusterKeys(members.stream().map(Member::owner).toList());
        final Map<String, List<Member>> villages = new LinkedHashMap<>();
        members.stream()
            .sorted(Comparator.comparing(value -> value.actorId().toString()))
            .forEach(member -> villages.computeIfAbsent(keys.getOrDefault(member.owner().bedSlotKey(), member.owner().bedSlotKey()),
                ignored -> new ArrayList<>()).add(member));
        final Map<ActorId, Location> centers = new HashMap<>();
        for (List<Member> village : villages.values()) {
            final Location center = averageCenter(village);
            for (Member member : village) {
                centers.put(member.actorId(), center.clone());
            }
        }
        return centers;
    }

    /**
     * Gives every connected bed slot one shared stable key.
     *
     * @param owners reserving owner keys
     * @return cluster key per bed-slot key
     */
    public static Map<String, String> clusterKeys(
        final Collection<VillageBedOwnerKey> owners
    ) {
        return clusterKeys(owners, false);
    }

    /**
     * Gives every connected bed slot one shared stable key, and keeps them: for the resident roster, the one record of
     * which beds make a village; every other caller reads the kept keys without writing.
     *
     * @param owners every recorded resident's owner key, with the beds that stand but are no home ({@link VillagerStandingBeds})
     * @return cluster key per bed-slot key
     */
    public static Map<String, String> recordClusterKeys(final Collection<VillageBedOwnerKey> owners) {
        return clusterKeys(owners, true);
    }

    private static Map<String, String> clusterKeys(final Collection<VillageBedOwnerKey> owners, final boolean record) {
        final Map<String, String> keys = new HashMap<>();
        final List<List<VillageBedOwnerKey>> clusters = new ArrayList<>();
        final Map<String, VillageBedOwnerKey> remaining = new LinkedHashMap<>();
        owners.stream()
            .sorted(Comparator.comparing(VillageBedOwnerKey::bedSlotKey))
            .forEach(owner -> remaining.putIfAbsent(owner.bedSlotKey(), owner));
        while (!remaining.isEmpty()) {
            final VillageBedOwnerKey first = remaining.values().iterator().next();
            final List<VillageBedOwnerKey> cluster = new ArrayList<>();
            final ArrayDeque<VillageBedOwnerKey> open = new ArrayDeque<>();
            open.add(first);
            remaining.remove(first.bedSlotKey());
            while (!open.isEmpty()) {
                final VillageBedOwnerKey current = open.removeFirst();
                cluster.add(current);
                for (VillageBedOwnerKey candidate : List.copyOf(remaining.values())) {
                    if (sameNeighborhood(current, candidate)) {
                        remaining.remove(candidate.bedSlotKey());
                        open.addLast(candidate);
                    }
                }
            }
            clusters.add(cluster);
            keys.putAll(keysOf(cluster));
        }
        unique(clusters, keys);
        if (record) {
            memory.record(keys);
        }
        return Map.copyOf(keys);
    }

    /**
     * Makes every village key name one group of beds (villagers-review on 58c5d3f: a kept village split in two, by a bed
     * broken between its halves or a gap opening, would give both halves its kept key, and one village's plots, pits,
     * quarry, wall and name would be the other's). A key carried in more than one group stays with the group with most
     * beds carrying it, then the one holding the bed whose slot key it is, then the one whose smallest bed key is least;
     * every other group's beds that carry it take that group's smallest such bed key not already in use, a new village
     * whose works begin afresh.
     */
    private static void unique(final List<List<VillageBedOwnerKey>> clusters, final Map<String, String> keys) {
        final Map<String, List<List<VillageBedOwnerKey>>> holders = new HashMap<>();
        for (List<VillageBedOwnerKey> cluster : clusters) {
            cluster.stream().map(bed -> keys.get(bed.bedSlotKey())).distinct()
                .forEach(key -> holders.computeIfAbsent(key, ignored -> new ArrayList<>()).add(cluster));
        }
        final java.util.Set<String> used = new java.util.HashSet<>(keys.values());
        for (Map.Entry<String, List<List<VillageBedOwnerKey>>> held : holders.entrySet()) {
            if (held.getValue().size() < 2) {
                continue;
            }
            final String key = held.getKey();
            final List<VillageBedOwnerKey> keeper = held.getValue().stream()
                .min(Comparator.comparingLong((List<VillageBedOwnerKey> cluster) -> -cluster.stream()
                        .filter(bed -> key.equals(keys.get(bed.bedSlotKey()))).count())
                    .thenComparing(cluster -> cluster.stream().noneMatch(bed -> bed.bedSlotKey().equals(key)))
                    .thenComparing(cluster -> cluster.stream().map(VillageBedOwnerKey::bedSlotKey).min(String::compareTo).orElseThrow()))
                .orElseThrow();
            for (List<VillageBedOwnerKey> cluster : held.getValue()) {
                if (cluster == keeper) {
                    continue;
                }
                final List<VillageBedOwnerKey> carrying = cluster.stream().filter(bed -> key.equals(keys.get(bed.bedSlotKey()))).toList();
                final String fresh = carrying.stream().map(VillageBedOwnerKey::bedSlotKey).filter(slot -> !used.contains(slot))
                    .min(String::compareTo)
                    .orElseGet(() -> cluster.stream().map(VillageBedOwnerKey::bedSlotKey).filter(slot -> !used.contains(slot))
                        .min(String::compareTo).orElseThrow());
                used.add(fresh);
                carrying.forEach(bed -> keys.put(bed.bedSlotKey(), fresh));
            }
        }
    }

    /**
     * Each bed's key in a group of chained beds: a bed kept under a key keeps it, so two villages that grow into each other
     * keep their own keys; a bed not yet kept takes the key of the nearest kept bed of its group, the smaller key among
     * equals; a group with no kept bed is a new village, keyed by its smallest bed key.
     */
    private static Map<String, String> keysOf(final List<VillageBedOwnerKey> cluster) {
        final Map<String, String> keys = new HashMap<>();
        final List<VillageBedOwnerKey> kept = new ArrayList<>();
        for (VillageBedOwnerKey member : cluster) {
            memory.keyOf(member.bedSlotKey()).ifPresent(key -> {
                keys.put(member.bedSlotKey(), key);
                kept.add(member);
            });
        }
        final String fresh = cluster.stream().map(VillageBedOwnerKey::bedSlotKey).min(String::compareTo).orElseThrow();
        for (VillageBedOwnerKey member : cluster) {
            if (keys.containsKey(member.bedSlotKey())) {
                continue;
            }
            keys.put(member.bedSlotKey(), kept.stream()
                .min(Comparator.comparingDouble((VillageBedOwnerKey other) -> {
                    final double dx = other.bedX() - member.bedX();
                    final double dz = other.bedZ() - member.bedZ();
                    return dx * dx + dz * dz;
                }).thenComparing(other -> keys.get(other.bedSlotKey())))
                .map(other -> keys.get(other.bedSlotKey()))
                .orElse(fresh));
        }
        return keys;
    }

    private static boolean sameNeighborhood(
        final VillageBedOwnerKey first,
        final VillageBedOwnerKey second
    ) {
        if (!first.worldUuid().equals(second.worldUuid())) {
            return false;
        }
        final double dx = first.bedX() - second.bedX();
        final double dz = first.bedZ() - second.bedZ();
        return dx * dx + dz * dz <= CLUSTER_LINK_BLOCKS * CLUSTER_LINK_BLOCKS;
    }

    /** The same bed-center mean for reconciled residents and an unattended village's recorded homes. */
    static Location averageCenter(final List<Member> cluster) {
        final double[] middle = middle(cluster.stream().map(Member::owner).toList());
        return new Location(cluster.getFirst().world(), middle[0], middle[1], middle[2]);
    }

    /**
     * Finds the middle of a village, which every distance rule goes by: the mean of its beds.
     *
     * @param beds the village's beds, at least one
     * @return its x, y and z
     */
    public static double[] middle(final Collection<VillageBedOwnerKey> beds) {
        double x = 0.0D;
        double y = 0.0D;
        double z = 0.0D;
        for (VillageBedOwnerKey bed : beds) {
            x += bed.bedX() + 0.5D;
            y += bed.bedY();
            z += bed.bedZ() + 0.5D;
        }
        final double count = beds.size();
        return new double[] {x / count, y / count, z / count};
    }

    /**
     * One clustered resident.
     *
     * @param actorId Core actor identity
     * @param owner bed-slot owner key
     * @param world loaded world holding the bed
     */
    public record Member(ActorId actorId, VillageBedOwnerKey owner, World world) {
        /** Validates all members. */
        public Member {
            java.util.Objects.requireNonNull(actorId, "actorId");
            java.util.Objects.requireNonNull(owner, "owner");
            java.util.Objects.requireNonNull(world, "world");
        }
    }
}
