package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerPlanDamageStore;
import ai.epic.villagers.plan.VillagerVillagePlan;
import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Mirrors {@link VillagerVillagePlans}' witnessed damage claims in {@link VillagerPlanDamageStore}, so a restart does
 * not forget a broken house, door or path ("All the village built": "Keep house, door and path damage
 * across restarts").
 *
 * <p>The plan owner decides every claim and tells this owner of each one it adds ({@link #keep}) and each one that ends
 * ({@link #forget}); at a start it takes back the kept claims of the plans it holds ({@link #restore}). Nothing here
 * grants a repair: the plan owner inspects a restored claim against its plan and the world before it offers the cell.
 * Without a store, as in a fixture, every call does nothing and the claims live in the plan owner's memory only. A
 * store that fails is logged and never stops the caller: an unread table restores nothing, an unwritten claim stands in
 * memory until the next start, and an unremoved row is inspected again and dropped at that start. Server-thread
 * only; each call is one blocking database transaction.</p>
 */
final class VillagerPlanDamageJournal {
    private final VillagerPlanDamageStore store;
    private final Logger logger;

    /**
     * @param store the table, or null to keep nothing
     * @param logger where a failed read or write is said
     */
    VillagerPlanDamageJournal(final VillagerPlanDamageStore store, final Logger logger) {
        this.store = store;
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Reads the kept claims of the plans given, each in its plan's own world. A row of a village without a plan here,
     * or of another world than its plan's, stays stored and unused.
     *
     * @param plans the plans the owner holds, by village key
     * @return the claims by village key, only villages with one
     */
    Map<String, Set<VillagerVillagePlans.Missing>> restore(final Map<String, VillagerVillagePlan> plans) {
        final Map<String, Set<VillagerVillagePlans.Missing>> claims = new LinkedHashMap<>();
        if (this.store == null) {
            return claims;
        }
        final Map<String, List<VillagerPlanDamageStore.Cell>> kept;
        try {
            kept = this.store.load();
        } catch (IOException failure) {
            this.logger.warning("Plan damage not read (" + failure.getMessage()
                + "); damage to houses, doors and paths from before this start is not mended.");
            return claims;
        }
        kept.forEach((key, cells) -> {
            final VillagerVillagePlan plan = plans.get(key);
            for (VillagerPlanDamageStore.Cell cell : cells) {
                if (plan != null && plan.worldId().equals(cell.worldId())) {
                    claims.computeIfAbsent(key, ignored -> new HashSet<>())
                        .add(new VillagerVillagePlans.Missing(cell.x(), cell.y(), cell.z(), cell.blockData()));
                }
            }
        });
        return claims;
    }

    /**
     * Keeps new claims of a village.
     *
     * @param key village cluster key
     * @param world the plan's world
     * @param added the claims just added, with the block data the plan records
     */
    void keep(final String key, final UUID world, final List<VillagerVillagePlans.Missing> added) {
        if (this.store == null || added.isEmpty()) {
            return;
        }
        try {
            this.store.add(key, added.stream()
                .map(cell -> new VillagerPlanDamageStore.Cell(world, cell.x(), cell.y(), cell.z(), cell.blockData())).toList());
        } catch (IOException failure) {
            this.logger.warning("Village " + key + "'s plan damage was not kept (" + failure.getMessage()
                + "); it is mended in this run and forgotten at a restart.");
        }
    }

    /**
     * Drops a claim that ended.
     *
     * @param key village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     */
    void forget(final String key, final int x, final int y, final int z) {
        if (this.store == null) {
            return;
        }
        try {
            this.store.remove(key, x, y, z);
        } catch (IOException failure) {
            this.logger.warning("Village " + key + "'s ended plan damage at " + x + "," + y + "," + z + " was not forgotten ("
                + failure.getMessage() + "); the next start inspects it again.");
        }
    }
}
