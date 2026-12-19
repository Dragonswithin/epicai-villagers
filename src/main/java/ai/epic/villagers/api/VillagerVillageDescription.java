package ai.epic.villagers.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The plain facts Villagers holds about one village now (since Villagers API 2.14), from
 * {@link VillagerVillageService#description}: where it lies, how large it is, who lives there, what
 * it has, what it can and cannot make, and its nearest neighbour. Every value is read from what
 * Villagers already keeps (its roster, the latest resident capture, its surveys and plans); nothing
 * is written by a model, and nothing is known of what players built or did there. A value Villagers
 * has not learned yet is empty or zero, as each component says. Immutable and Bukkit-free, so a
 * consumer may carry it to background work.
 *
 * @param villageKey the village's key
 * @param name the name a consumer stored for it, if any
 * @param biomeKey the biome at the village centre, as Minecraft names it, such as
 *     {@code minecraft:taiga}
 * @param villageType the kind of village Villagers builds it as, from that biome: {@code plains},
 *     {@code desert}, {@code savanna}, {@code taiga} or {@code snowy}; {@code plains} for any biome
 *     that is none of the others
 * @param heightAboveSeaLevel blocks from the world's sea level up to the centre, negative below it
 * @param radiusBlocks horizontal radius of the village's extent, as {@link VillagerVillageSnapshot}
 * @param residents how many recorded residents live in it, their bodies loaded or not
 * @param professions how many residents have each profession, by profession id, ordered by id
 * @param houses buildings of its recorded plan that hold a bed and are still tracked; empty until
 *     the plan has been recorded and checked
 * @param buildings every piece of its recorded plan: houses, paths, lampposts, the well and the
 *     rest; empty until the plan has been recorded
 * @param bells bells its survey knows (the meeting well)
 * @param gatherBuilding whether a building has been chosen for the village to gather in under an
 *     alarm
 * @param storageChests chests and barrels its survey knows
 * @param workstations how many workstations of each kind its survey knows, by block key such as
 *     {@code minecraft:smithing_table}, ordered by key; one whose chunk is not loaded now is left
 *     out
 * @param farmlandCells field cells its farmers work
 * @param quarry whether it has a quarry
 * @param wallColumns columns of its planned wall, whatever is built of them yet; empty while no wall
 *     is planned
 * @param crafterRoles the crafting professions present among its residents ({@code carpenter},
 *     {@code blacksmith}, {@code stone_mason}, {@code baker}), ordered
 * @param cannotMake things no resident there can make, by item key: empty when a carpenter,
 *     blacksmith or stone mason lives there; otherwise the listed items a stand-in crafter does not
 *     make (iron tools, a shield, a bow, a crossbow, iron armour; since 2.17 no longer a bucket, which
 *     a stand-in makes from iron it smelts)
 * @param nearest the nearest other village observed now in the same world, if any
 * @param oldestResidentRecordedAt when the longest-recorded of its present residents was recorded;
 *     the village is at least that old to Villagers
 */
public record VillagerVillageDescription(
    String villageKey,
    Optional<String> name,
    String biomeKey,
    String villageType,
    int heightAboveSeaLevel,
    double radiusBlocks,
    int residents,
    Map<String, Integer> professions,
    Optional<Integer> houses,
    Optional<Integer> buildings,
    int bells,
    boolean gatherBuilding,
    int storageChests,
    Map<String, Integer> workstations,
    int farmlandCells,
    boolean quarry,
    Optional<Integer> wallColumns,
    List<String> crafterRoles,
    List<String> cannotMake,
    Optional<Neighbour> nearest,
    Optional<Instant> oldestResidentRecordedAt
) {
    /** Copies the collections, keeping their order, and validates the components. */
    public VillagerVillageDescription {
        Objects.requireNonNull(villageKey, "villageKey");
        name = name == null ? Optional.empty() : name;
        Objects.requireNonNull(biomeKey, "biomeKey");
        Objects.requireNonNull(villageType, "villageType");
        professions = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(Objects.requireNonNull(professions, "professions")));
        houses = houses == null ? Optional.empty() : houses;
        buildings = buildings == null ? Optional.empty() : buildings;
        workstations = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(Objects.requireNonNull(workstations, "workstations")));
        wallColumns = wallColumns == null ? Optional.empty() : wallColumns;
        crafterRoles = List.copyOf(Objects.requireNonNull(crafterRoles, "crafterRoles"));
        cannotMake = List.copyOf(Objects.requireNonNull(cannotMake, "cannotMake"));
        nearest = nearest == null ? Optional.empty() : nearest;
        oldestResidentRecordedAt = oldestResidentRecordedAt == null ? Optional.empty() : oldestResidentRecordedAt;
        if (residents < 0 || bells < 0 || storageChests < 0 || farmlandCells < 0 || !(radiusBlocks > 0.0D)) {
            throw new IllegalArgumentException("A village's counts are not negative and its radius is positive.");
        }
    }

    /**
     * The nearest other village.
     *
     * @param villageKey its key
     * @param name its stored name, if any
     * @param distanceBlocks horizontal distance between the two centres, in blocks
     * @param direction where it lies from this village, one of {@code north}, {@code north-east},
     *     {@code east}, {@code south-east}, {@code south}, {@code south-west}, {@code west},
     *     {@code north-west} (north is toward negative Z, east toward positive X)
     */
    public record Neighbour(String villageKey, Optional<String> name, double distanceBlocks, String direction) {
        /** Validates the components. */
        public Neighbour {
            Objects.requireNonNull(villageKey, "villageKey");
            name = name == null ? Optional.empty() : name;
            Objects.requireNonNull(direction, "direction");
            if (!(distanceBlocks >= 0.0D)) {
                throw new IllegalArgumentException("A distance is not negative.");
            }
        }
    }
}
