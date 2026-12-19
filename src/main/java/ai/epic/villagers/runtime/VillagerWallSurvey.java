package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.plan.VillagerRepairItems;
import ai.epic.villagers.wall.VillagerWallCells;
import ai.epic.villagers.wall.VillagerWallPalette;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Remembers what {@link VillagerWallBuilding}'s reads last found of each cell of a village's wall, so that how much
 * of it is built can be said for cells whose chunk is not loaded now. A wall lies at the edge of its village, and at
 * dawn, when {@link VillagerWallDays} says its line, hardly any of it is loaded.
 *
 * <p>The builder reports every read of a loaded cell by the cell's index in its village's current layout
 * ({@link #note}) and names that layout's cells again with each question, so this class keeps no cells of its own.
 * {@link #progress} counts the cells that take a block: built, never read, and read without their block, by the
 * block they take. {@link #open} lists the items the cells not read built take, a wooden piece in every wood
 * ({@link VillagerWallPalette#inAnyWood}) and a torch beside a lantern, which is what a builder keeps in its pockets
 * ({@link VillagerWallBuilding#reserved}); a cell never read counts as open there, so nothing is stored for want of
 * a read. A gate's opening takes no block and is left out of both. A changed layout is forgotten whole
 * ({@link #forget}). Memory only: after a restart, or a park that stops the builder, every cell is unread until a
 * builder comes by. Server-thread only.</p>
 */
final class VillagerWallSurvey {
    /**
     * What the reads so far say of one village's wall.
     *
     * @param laidOut whether the village has a wall layout to build from yet
     * @param planned the cells of the wall and its light posts that take a block, a gate's opening left out
     * @param built those last read holding their block
     * @param unread those not read since the layout was installed, whose state is not known
     * @param waiting the blocks the cells last read without their block take, by the item the palette names
     */
    record Progress(boolean laidOut, int planned, int built, int unread, Map<ItemKey, Integer> waiting) {
        /** A village with no wall layout yet. */
        static final Progress NONE = new Progress(false, 0, 0, 0, Map.of());

        Progress {
            waiting = Map.copyOf(waiting);
        }
    }

    /** One layout's reads, by the cell's index in it. */
    private static final class Seen {
        private final BitSet read = new BitSet();
        private final BitSet built = new BitSet();
        /** The answer of {@link #open}; null after a cell's state changed, until asked for again. */
        private Set<ItemKey> open;
    }

    private final Map<String, Seen> seen = new HashMap<>();

    /**
     * Remembers one read of a loaded cell.
     *
     * @param village village cluster key
     * @param index the cell's index in the village's current layout
     * @param built whether the cell held what the plan puts there
     */
    void note(final String village, final int index, final boolean built) {
        final Seen seen = this.seen.computeIfAbsent(village, ignored -> new Seen());
        seen.read.set(index);
        if (seen.built.get(index) != built) {
            seen.built.set(index, built);
            seen.open = null;
        }
    }

    /**
     * @param village village cluster key
     * @param cells the village's current layout
     * @return the items its cells not read built take
     */
    Set<ItemKey> open(final String village, final List<VillagerWallCells.Cell> cells) {
        final Seen seen = this.seen.computeIfAbsent(village, ignored -> new Seen());
        if (seen.open == null) {
            final Set<ItemKey> open = new HashSet<>();
            for (int at = 0; at < cells.size(); at++) {
                if (cells.get(at).clearOnly() || seen.built.get(at)) {
                    continue;
                }
                final ItemKey item = VillagerRepairItems.item(cells.get(at).blockData()).orElseThrow();
                VillagerWallPalette.inAnyWood(item.value()).forEach(key -> open.add(new ItemKey(key)));
                if (VillagerWallBuilding.LANTERN.equals(item)) {
                    open.add(VillagerWallBuilding.TORCH);
                }
            }
            seen.open = Set.copyOf(open);
        }
        return seen.open;
    }

    /**
     * @param village village cluster key
     * @param cells the village's current layout
     * @return what the reads so far say of it
     */
    Progress progress(final String village, final List<VillagerWallCells.Cell> cells) {
        final Seen seen = this.seen.computeIfAbsent(village, ignored -> new Seen());
        int planned = 0;
        int built = 0;
        int unread = 0;
        final Map<ItemKey, Integer> waiting = new HashMap<>();
        for (int at = 0; at < cells.size(); at++) {
            if (cells.get(at).clearOnly()) {
                continue;
            }
            planned++;
            if (seen.built.get(at)) {
                built++;
            } else if (!seen.read.get(at)) {
                unread++;
            } else {
                waiting.merge(VillagerRepairItems.item(cells.get(at).blockData()).orElseThrow(), 1, Integer::sum);
            }
        }
        return new Progress(true, planned, built, unread, waiting);
    }

    /** Forgets a village's reads, whose layout changed. */
    void forget(final String village) {
        this.seen.remove(village);
    }

    /** Forgets every village's reads. */
    void clear() {
        this.seen.clear();
    }
}
