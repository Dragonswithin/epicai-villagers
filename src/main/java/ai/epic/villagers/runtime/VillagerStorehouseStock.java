package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Tells producers whether their village's chests still take what they make (
 * producers stop at a storage cap and start again once the stock falls to three quarters).
 *
 * <p>A village's stock is what its catalogued storage chests hold
 * ({@link VillagerVillageFeatureCatalog}, {@code STORAGE}), read through
 * {@link VillagerStorehouse.ContentsReader} in loaded chunks only and summed by
 * {@link VillagerStorageCaps#group}; it is read again at most every {@link #REFRESH_TICKS}. A
 * group {@link #accepts} more until its stock reaches its cap, then not until the stock falls to
 * {@link #RESUME_NUMERATOR}/{@link #RESUME_DENOMINATOR} of the cap, so a producer does not stop and
 * start with every item taken out. {@link #room} is how many more fit under the cap, for a deposit.
 * A chest in an unloaded chunk counts as empty. Each pause and resume is logged. Server-thread
 * only.</p>
 */
public final class VillagerStorehouseStock {
    /** Stands for the food group when asking whether a village's chests take more food. */
    public static final ItemKey FOOD = new ItemKey("minecraft:bread");
    /** Stands for the log group when asking whether a village's chests take more logs. */
    public static final ItemKey LOG = new ItemKey("minecraft:oak_log");
    /** Stands for a village's stone group when its chests are asked for the cobblestone of stone tools. */
    public static final ItemKey COBBLESTONE = new ItemKey("minecraft:cobblestone");
    static final long REFRESH_TICKS = 200L;
    static final int RESUME_NUMERATOR = 3;
    static final int RESUME_DENOMINATOR = 4;

    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final VillagerStorageCaps caps;
    private final Logger logger;
    private final Map<String, Map<String, Integer>> stock = new HashMap<>();
    private final Map<String, Long> readTick = new HashMap<>();
    private final Set<String> paused = new HashSet<>();
    /** Villages whose last look found a chest not loaded: their stock is not known now. */
    private final Set<String> unread = new HashSet<>();

    /**
     * Creates the reader.
     *
     * @param catalog the villages' features, their storage among them
     * @param contents reads a chest's contents
     * @param caps the operator's caps
     * @param logger plugin logger
     */
    public VillagerStorehouseStock(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final VillagerStorageCaps caps,
        final Logger logger
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.caps = Objects.requireNonNull(caps, "caps");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Reports whether a village's chests still take an item.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param item what a producer makes
     * @param currentTick server tick
     * @return false from the cap until the stock falls to three quarters of it
     */
    public boolean accepts(final String villageKey, final World world, final ItemKey item, final long currentTick) {
        final String group = VillagerStorageCaps.group(item);
        final int held = this.read(villageKey, world, currentTick).getOrDefault(group, 0);
        if (this.unread.contains(villageKey)) {
            // A chest not read is not an empty chest: the village is "not short", never "short". Wrong work not done
            // costs a day; wrong work done costs food, tools and lives (Minds, 2026-11-13).
            return false;
        }
        final int cap = this.caps.cap(item);
        final String key = villageKey + "|" + group;
        if (held >= cap && this.paused.add(key)) {
            this.logger.info("Village " + villageKey + " has " + held + " " + group + " (cap " + cap + "); producers pause it.");
        } else if (held * RESUME_DENOMINATOR <= cap * RESUME_NUMERATOR && this.paused.remove(key)) {
            this.logger.info("Village " + villageKey + " has " + held + " " + group + " (cap " + cap + "); producers resume it.");
        }
        return !this.paused.contains(key);
    }

    /**
     * Reports how many more of an item a village's chests take under its cap.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param item an item
     * @param currentTick server tick
     * @return 0 to the cap
     */
    public int room(final String villageKey, final World world, final ItemKey item, final long currentTick) {
        final int held = this.read(villageKey, world, currentTick).getOrDefault(VillagerStorageCaps.group(item), 0);
        return this.unread.contains(villageKey) ? 0 : Math.max(0, this.caps.cap(item) - held);
    }

    /**
     * Reports whether a village's stock is known now.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param currentTick server tick
     * @return false while any of its chests is in an unloaded chunk; {@link #held} then answers from the last whole look
     */
    public boolean whole(final String villageKey, final World world, final long currentTick) {
        this.read(villageKey, world, currentTick);
        return !this.unread.contains(villageKey);
    }

    /**
     * Reports how many items of an item's group a village's chests hold.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param item an item
     * @param currentTick server tick
     * @return the group's count across the village's chests as last read whole; 0 before any whole look
     */
    public int held(final String villageKey, final World world, final ItemKey item, final long currentTick) {
        return this.read(villageKey, world, currentTick).getOrDefault(VillagerStorageCaps.group(item), 0);
    }

    /** Forgets every reading and pause. */
    public void stop() {
        this.stock.clear();
        this.readTick.clear();
        this.unread.clear();
        this.paused.clear();
    }

    private Map<String, Integer> read(final String villageKey, final World world, final long currentTick) {
        final Long last = this.readTick.get(villageKey);
        if (last != null && currentTick < last + REFRESH_TICKS && currentTick >= last) {
            return this.stock.get(villageKey);
        }
        final Map<String, Integer> groups = new HashMap<>();
        boolean whole = true;
        for (VillagerVillageFeatureCatalog.Feature chest : this.catalog.features(villageKey, VillagerVillageFeatureKind.STORAGE)) {
            if (!chest.worldId().equals(world.getUID())) {
                continue;
            }
            whole &= this.contents.loaded(world, chest.x(), chest.y(), chest.z());
            this.contents.contents(world, chest.x(), chest.y(), chest.z())
                .forEach((item, amount) -> groups.merge(VillagerStorageCaps.group(item), amount, Integer::sum));
        }
        this.readTick.put(villageKey, currentTick);
        if (!whole) {
            // The last whole look stays what is known; a part look would count the unread chests as empty.
            this.unread.add(villageKey);
            return this.stock.computeIfAbsent(villageKey, ignored -> new HashMap<>());
        }
        this.unread.remove(villageKey);
        this.stock.put(villageKey, groups);
        return groups;
    }
}
