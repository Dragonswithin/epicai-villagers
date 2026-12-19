package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.villagers.mining.VillagerQuarryStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Retires with a record a quarry's submitted pickup reviews that can never settle (in the question
 * dialog: "Retire with a record"). On the test server, Stonefield's miner cut dirt and cobblestone whose drops fell where no body
 * can stand. Core refused their pickups, and after a restart the rows in review only grew.
 *
 * <p>{@link VillagerQuarry} calls {@link #check} for each village on every pass. At most once per {@link #CHECK_TICKS}
 * per village, it reads Core's receipt for each review in {@code original_pickup_unconfirmed}. It runs on its own
 * schedule because the quarry's reviewed pass runs only while no live recovery window is open, and a busy quarry always
 * has one. A review is marked {@link VillagerQuarryStore#LOST} only when Core answers {@code pickup_not_found}, the
 * quarry's own pit column lies in a loaded chunk, where its drops fall, and no valid item entity with the original's UUID
 * is loaded. Otherwise it stays for the quarry's exact retry. A marked row stays as the record and is not checked again.
 * One line names it with the village's lost count, and nothing is refunded, recreated or asked of Core. Each check
 * that leaves reviews standing logs Core's answers, counted by code, at most once per {@link #SAY_TICKS}. Server-thread
 * only; blocking database work, one read per review per check.</p>
 */
final class VillagerQuarryLostDrops {
    /** How often a village's reviews are checked: a minute. */
    static final long CHECK_TICKS = 1_200L;
    /** How often the answers left standing are said: ten minutes. */
    static final long SAY_TICKS = 12_000L;

    private final VillagerQuarryStore store;
    private final Logger logger;
    private final Map<String, Long> nextCheck = new HashMap<>();
    private final Map<String, Long> nextSaid = new HashMap<>();

    /**
     * @param store the quarry's durable records
     * @param logger where a retired drop and the standing answers are said
     */
    VillagerQuarryLostDrops(final VillagerQuarryStore store, final Logger logger) {
        this.store = Objects.requireNonNull(store, "store");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Retires each of a village's submitted reviews whose original is gone, when a check is due.
     *
     * @param key the village
     * @param residents the residents captured this pass, whose worlds are read
     * @param pit the village's quarry, null when it has none now
     * @param receipt Core's receipt read for a pickup
     * @param currentTick server tick
     * @return how many rows were retired
     */
    int check(final String key, final List<VillagerResidentView> residents, final VillagerQuarryStore.Quarry pit,
              final Function<PickupRequestId, ApiResult<PickupReceipt>> receipt, final long currentTick) {
        if (pit == null || currentTick < this.nextCheck.getOrDefault(key, Long.MIN_VALUE)) {
            return 0;
        }
        this.nextCheck.put(key, currentTick + CHECK_TICKS);
        final List<VillagerQuarryStore.OwedPickup> reviews;
        try {
            reviews = this.store.loadSubmittedPickupReviews(key);
        } catch (IOException failure) {
            this.logger.warning("Quarry lost-drop check for village " + key + " failed: " + failure.getMessage());
            return 0;
        }
        int retired = 0;
        final Map<String, Integer> standing = new TreeMap<>();
        for (VillagerQuarryStore.OwedPickup owed : reviews) {
            final String code = receipt.apply(owed.pickup().orElseThrow()).code();
            final World world = residents.stream().map(VillagerResidentView::world)
                .filter(candidate -> candidate != null && candidate.getUID().equals(owed.drop().worldId())).findFirst().orElse(null);
            try {
                if ("pickup_not_found".equals(code) && this.retire(key, owed, world, pit)) {
                    retired++;
                    continue;
                }
            } catch (IOException failure) {
                this.logger.warning("Quarry lost-drop mark for village " + key + " failed: " + failure.getMessage());
                return retired;
            }
            standing.merge(code, 1, Integer::sum);
        }
        if (!standing.isEmpty() && currentTick >= this.nextSaid.getOrDefault(key, Long.MIN_VALUE)) {
            this.nextSaid.put(key, currentTick + SAY_TICKS);
            this.logger.info("Quarry in village " + key + " keeps " + standing.values().stream().mapToInt(Integer::intValue).sum()
                + " pickup review(s) standing; Core answers " + standing + ".");
        }
        return retired;
    }

    /**
     * Marks one submitted review lost when its original is gone.
     *
     * @param key the village
     * @param owed the original under review, whose pickup Core no longer knows
     * @param world the original's world, null when no resident there is captured
     * @param pit the quarry, null when the village has none now
     * @return whether the row was retired
     * @throws IOException on database failure
     */
    boolean retire(final String key, final VillagerQuarryStore.OwedPickup owed, final World world, final VillagerQuarryStore.Quarry pit)
        throws IOException {
        if (world == null || pit == null || !world.getUID().equals(owed.drop().worldId()) || !world.isChunkLoaded(pit.x() >> 4, pit.z() >> 4)) {
            return false;
        }
        if (world.getEntity(owed.drop().entityId()) instanceof org.bukkit.entity.Item item && item.isValid()) {
            return false;
        }
        if (!this.store.markLost(key, owed)) {
            return false;
        }
        this.logger.info("Quarry in village " + key + " records original drop " + owed.drop().entityId() + " ("
            + owed.drop().item().value() + " x" + owed.drop().amount() + ") as lost: Core no longer knows pickup "
            + owed.pickup().map(id -> id.value().toString()).orElse("none") + " and the item is gone; it is not checked again ("
            + this.store.lostDrops(key) + " lost in this village).");
        return true;
    }
}
