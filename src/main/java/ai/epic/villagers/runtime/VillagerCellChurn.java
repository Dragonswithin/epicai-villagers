package ai.epic.villagers.runtime;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Watches the cells the village builds and breaks, so two of its own rules cannot undo each other in one cell unseen
 * (Minds, as director, 2026-11-15: at village 4 the repairs put back planks beside a door as house wall and the barricade
 * look broke them as a barricade, five times in an hour, spending planks).
 *
 * <p>A repair's placing and a barricade's placing are a building of a cell, a barricade's opening a breaking of it
 * ({@link #mayChange}). Once a cell has been built and broken twice over within {@link #WINDOW_TICKS}, a further change
 * is held back for the rest of that window and a warning says so once, naming who would change it; anything else that
 * builds or breaks there is no concern of this owner. Memory only; server-thread only.</p>
 */
final class VillagerCellChurn {
    /** How long a cell's changes are remembered: a game day. */
    static final long WINDOW_TICKS = 24_000L;
    /** Changes of one cell within the window after which the next is held back: built, broken, built, broken. */
    static final int MAX_CHANGES = 4;

    /** What a change does to its cell. */
    enum Change {
        BUILT,
        BROKEN
    }

    private record Entry(Change change, long tick) {
    }

    private final Logger logger;
    private final Map<String, Deque<Entry>> cells = new HashMap<>();
    private final Set<String> said = new HashSet<>();

    /** @param logger where a held-back change is said */
    VillagerCellChurn(final Logger logger) {
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    /**
     * Records a change the village is about to make in a cell, unless the cell has turned too often lately.
     *
     * @param world the cell's world
     * @param x block x
     * @param y block y
     * @param z block z
     * @param change what the change does
     * @param who who would make it, for the line
     * @param currentTick server tick
     * @return whether the change may go ahead
     */
    boolean mayChange(final UUID world, final int x, final int y, final int z, final Change change, final String who, final long currentTick) {
        final String key = world + ":" + x + "," + y + "," + z;
        final Deque<Entry> history = this.cells.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        while (!history.isEmpty() && currentTick - history.peekFirst().tick() >= WINDOW_TICKS) {
            history.pollFirst();
        }
        if (history.isEmpty()) {
            this.said.remove(key);
        }
        if (!history.isEmpty() && history.peekLast().change() == change) {
            // The same change again (a step asked anew) is no turn of the cell.
            return true;
        }
        if (history.size() >= MAX_CHANGES) {
            if (this.said.add(key)) {
                this.logger.warning("The cell at " + x + "," + y + "," + z + " has been built and broken by the village "
                    + MAX_CHANGES / 2 + " times within a game day, its own rules undoing each other; " + who + " leaves it as it is"
                    + " until the day is over.");
            }
            return false;
        }
        history.addLast(new Entry(change, currentTick));
        return true;
    }
}
