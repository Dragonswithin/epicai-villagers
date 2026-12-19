package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import java.util.*;

/**
 * Judges whether a replant outside the village keeps clear of what the village uses, by a fixed margin (the maintainer,
 * 2026-12-01, in the question dialog: "Wider no-plant margin"): no sapling is replanted within {@link #MARGIN} blocks,
 * on either horizontal axis, of a recorded house, path, plot or pen footprint or a wall column
 * ({@link VillagerTreeReplantPolicy.Area#growthUses}). It replaced Core's native growth-envelope read: a Core JFR of
 * the test server (2026-12-01) put that read, made for every waiting replant on every pass, at about 5% of the server thread.
 * A tree larger than the margin can still reach a use; the maintainer accepted that when choosing the margin.
 *
 * <p>Pure, stateless and Bukkit-free; it always answers. Inside the village (the walls, or a use with
 * {@link VillagerTreeReplantPolicy#BUILT_MARGIN}) is refused before this is asked.</p>
 */
final class VillagerTreeGrowthClearance implements VillagerTreeReplantPolicy.GrowthClearance {
    /** How far, in blocks, a replanted base stays from every recorded use and wall column. */
    static final int MARGIN = 4;

    @Override public Optional<Boolean> clear(VillagerTreeBasePolicy.Key tree,
        VillagerTreeBasePolicy.Replant bill, List<VillagerTreeReplantPolicy.Box> uses) {
        for (BlockCoordinate base : tree.root().bases()) {
            if (uses.stream().anyMatch(use -> use.contains(base.x(), base.z(), MARGIN))) {
                return Optional.of(false);
            }
        }
        return Optional.of(true);
    }
}
