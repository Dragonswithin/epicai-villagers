package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Says whether a village's storage chests can be read now, so that a chest in an unloaded chunk is "not read" and
 * never "empty" (Minds, 2026-11-13: a chest reads only where a resident or a player stands within about two chunks
 * of it, and owners that took an unread chest for an empty one dug dirt and felled trees for a village whose chests
 * sat at their caps).
 *
 * <p>{@link VillagerStorehouse.ContentsReader#loaded} answers for one chest; {@link #whole} answers for a village:
 * true when every remembered storage focus is readable, and for a village with none. A temporarily
 * inaccessible standing place affects the trip to a chest, independently of reading its native contents. Every
 * owner that decides from what the chests hold asks it first and waits when it says no: the caps read "not
 * short", the storehouse does not take an unserved turn for "nothing there", a crafter's stale-order clock stands
 * still, a trader is not planned, a pickup for the village is not taken and a crater is not filled. {@link #say}
 * writes one line a village each time the count of its unread chests changes, and one when all are read again, so
 * a watch reads the wait for what it is. {@link #contents}, {@link #count} and {@link #level} read what a village's chests
 * hold, and where the first stands, for the owners that need it (moved from the runtime host; they read loaded chests
 * only and count an unloaded one as holding nothing, so an owner asks {@link #whole} first where that matters). Reads
 * only; nothing here loads a chunk, though these reads let the catalog forget a chest they find gone. {@link #stock} is
 * the report's read, which does not. A read-only order choice may supply the same ordered storage blocks to both
 * checks. Each still performs its own native loaded checks before using a site. Server-thread only.</p>
 */
final class VillagerChestReads {
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final Function<UUID, World> worlds;
    private final Logger logger;
    private final Map<String, Integer> said = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param catalog the villages' features, their storage among them
     * @param contents the chest reader: whether a chest is loaded, and what a loaded one holds
     * @param worlds a world by id, null when it is not loaded
     * @param logger plugin logger
     */
    VillagerChestReads(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final Function<UUID, World> worlds,
        final Logger logger
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param villageKey village cluster key
     * @return how many of its storage chests are not loaded now, and how many it has
     */
    int[] counts(final String villageKey) {
        final var chests = this.catalog.storageBlocks(villageKey);
        return new int[] {unread(chests), chests.size()};
    }

    /**
     * What a village's storage chests are and hold, for a report.
     *
     * @param chests how many it has
     * @param unread how many of them are not loaded, which {@code contents} leaves out
     * @param contents what the loaded ones hold, by item
     */
    record Stock(int chests, int unread, Map<ai.epic.core.api.inventory.ItemKey, Integer> contents) {
        /** Copies the contents. */
        Stock {
            contents = Map.copyOf(contents);
        }
    }

    /**
     * Reads a village's stock and leaves no trace: unlike the other reads it goes by
     * {@link VillagerVillageFeatureCatalog#standingStorage}, so a chest that is gone is passed over and stays catalogued
     * until the villages' own reads find it gone.
     *
     * @param villageKey village cluster key
     * @return its chests, how many are not loaded, and what the loaded ones hold
     */
    Stock stock(final String villageKey) {
        final var chests = this.catalog.standingStorage(villageKey);
        return new Stock(chests.size(), this.unread(chests), this.contents(chests));
    }

    /**
     * @param villageKey village cluster key
     * @return the counts {@link #counts} would give, read without a trace as {@link #stock} is
     */
    int[] standing(final String villageKey) {
        final var chests = this.catalog.standingStorage(villageKey);
        return new int[] {this.unread(chests), chests.size()};
    }

    private int unread(final List<VillagerVillageFeatureCatalog.StorageBlock> chests) {
        int unread = 0;
        for (var chest : chests) {
            final World world = this.worlds.apply(chest.worldId());
            if (world == null || !this.contents.loaded(world, chest.x(), chest.y(), chest.z())) {
                unread++;
            }
        }
        return unread;
    }

    /**
     * @param villageKey village cluster key
     * @return whether every storage chest of the village can be read now; true for a village with none
     */
    boolean whole(final String villageKey) {
        return this.counts(villageKey)[0] == 0;
    }

    /** Checks current native readability for each site in an order decision's original catalog selection. */
    boolean whole(final List<VillagerVillageFeatureCatalog.StorageBlock> chests) {
        return unread(chests) == 0;
    }

    /**
     * Answers a yes-or-no question about a village's chests only when they are all read: an item is not picked up
     * for the village, and nothing else is done on its account, on chests not read.
     *
     * @param villageKey village cluster key
     * @param answer the answer from the chests' contents
     * @return the answer, or false while any chest is not read
     */
    boolean ifRead(final String villageKey, final java.util.function.BooleanSupplier answer) {
        return this.whole(villageKey) && answer.getAsBoolean();
    }

    /**
     * Chooses something from a village's chests only when they are all read: a crater is not filled from a count
     * that leaves the unread chests out.
     *
     * @param villageKey village cluster key
     * @param choice the choice from the chests' contents
     * @param <T> what is chosen
     * @return the choice, or empty while any chest is not read
     */
    <T> java.util.Optional<T> ifRead(final String villageKey, final java.util.function.Supplier<java.util.Optional<T>> choice) {
        return this.whole(villageKey) ? choice.get() : java.util.Optional.empty();
    }

    /**
     * Counts what a village holds for an owner that makes more when the count is low: a village whose chests are
     * not all read is "not short", so no ingot is smelted and no spare bucket made on a part count.
     *
     * @param villageKey village cluster key
     * @param held the count from the chests
     * @return the count, or {@code Integer.MAX_VALUE} while any chest is not read
     */
    int notShort(final String villageKey, final java.util.function.IntSupplier held) {
        return this.whole(villageKey) ? held.getAsInt() : Integer.MAX_VALUE;
    }

    /**
     * Writes a line for each village whose count of unread chests changed since it was last said.
     *
     * @param villageKeys the villages observed
     */
    void say(final Collection<String> villageKeys) {
        this.said.keySet().retainAll(villageKeys);
        for (String key : villageKeys) {
            final int[] counts = this.counts(key);
            final Integer before = this.said.put(key, counts[0]);
            if (counts[0] > 0 && !Integer.valueOf(counts[0]).equals(before)) {
                this.logger.info("Village " + key + " waits to read its chests: " + counts[0] + " of " + counts[1]
                    + " are not loaded. Work that goes by what they hold waits until somebody stands near them.");
            } else if (counts[0] == 0 && before != null && before > 0) {
                this.logger.info("Village " + key + " reads all " + counts[1] + " of its chests again.");
            }
        }
    }

    /** Forgets what was said. */
    void stop() {
        this.said.clear();
    }

    /**
     * @param villageKey village cluster key
     * @return what its storage chests hold, by item, read in loaded chunks
     */
    Map<ai.epic.core.api.inventory.ItemKey, Integer> contents(final String villageKey) {
        return contents(this.catalog.storageBlocks(villageKey));
    }

    /** Reads current quantities from the supplied sites, including readable stock without a walkable approach. */
    Map<ai.epic.core.api.inventory.ItemKey, Integer> contents(final List<VillagerVillageFeatureCatalog.StorageBlock> chests) {
        final Map<ai.epic.core.api.inventory.ItemKey, Integer> held = new HashMap<>();
        for (var chest : chests) {
            this.loadedContents(chest).forEach((item, amount) -> held.merge(item, amount, Integer::sum));
        }
        return held;
    }

    /**
     * @param villageKey village cluster key
     * @param item an item
     * @return how many of it its storage chests hold, read in loaded chunks
     */
    int count(final String villageKey, final ai.epic.core.api.inventory.ItemKey item) {
        return this.catalog.storageBlocks(villageKey).stream().mapToInt(chest -> this.loadedContents(chest).getOrDefault(item, 0)).sum();
    }

    /** Counts loaded same-world supplies within the village's usual storage height band. */
    int countAtVillageLevel(final VillagerResidentView resident, final ai.epic.core.api.inventory.ItemKey item) {
        final UUID world = resident.world().getUID();
        final int level = resident.villageCenter().getBlockY();
        return this.catalog.storageBlocks(resident.villageKey()).stream()
            .filter(chest -> chest.worldId().equals(world) && Math.abs(chest.y() - level) <= VillagerFarmSites.MAX_CLIMB)
            .mapToInt(chest -> this.loadedContents(chest).getOrDefault(item, 0)).sum();
    }

    private Map<ai.epic.core.api.inventory.ItemKey, Integer> loadedContents(final VillagerVillageFeatureCatalog.StorageBlock chest) {
        final World world = this.worlds.apply(chest.worldId());
        return world != null && this.contents.loaded(world, chest.x(), chest.y(), chest.z())
            ? this.contents.contents(world, chest.x(), chest.y(), chest.z()) : Map.of();
    }

    /**
     * @param villageKey village cluster key
     * @param fallback the height to answer for a village with no storage chest
     * @return the height of its first storage chest
     */
    int level(final String villageKey, final int fallback) {
        return this.catalog.features(villageKey, VillagerVillageFeatureKind.STORAGE).stream().findFirst()
            .map(chest -> chest.y()).orElse(fallback);
    }
}
