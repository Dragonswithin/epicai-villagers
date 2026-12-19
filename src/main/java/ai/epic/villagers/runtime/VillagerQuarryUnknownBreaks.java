package ai.epic.villagers.runtime;

import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.mining.VillagerQuarryStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Says when a quarry's journaled break that Core no longer knows may be given up. {@link VillagerQuarry} holds a
 * village's layout cursor while its original break lacks a verified result. Live on the test server, Firholt's quarry waited
 * from 2026-11-27 on one break whose request Core had forgotten and whose stone still stood, so the village cut no
 * cobblestone for its wall.
 *
 * <p>{@link #abandoned} is true only when all of these hold: Core's receipt read answers
 * {@code world_action_not_found}, which it gives only for a request it holds neither pending nor refused; the target cell's chunk is loaded in a world a captured resident stands in; the cell still holds the
 * block the break expected, so nothing was dug and no drop is owed; and that has been so on every check for
 * {@link #HOLD_TICKS}, which covers a Core journal still loading after a restart. Any other answer, an unloaded
 * cell or a changed block starts the wait again and the quarry keeps holding. The caller releases the intent and
 * logs it; this class keeps only the tick each village's break was first seen so, in memory. Server-thread only.</p>
 */
final class VillagerQuarryUnknownBreaks {
    /** How long a break must stay unknown to Core with its block standing before it is given up: five minutes. */
    static final long HOLD_TICKS = 6_000L;
    private static final String NOT_FOUND = "world_action_not_found";

    private final Function<WorldActionRequestId, String> receiptCode;
    private final VillagerQuarrySites.Ground ground;
    private final Map<String, Long> since = new HashMap<>();

    /**
     * @param receiptCode the code of Core's receipt read for a world action
     * @param ground the live block read, empty for an unloaded chunk
     */
    VillagerQuarryUnknownBreaks(final Function<WorldActionRequestId, String> receiptCode,
                                final VillagerQuarrySites.Ground ground) {
        this.receiptCode = Objects.requireNonNull(receiptCode, "receiptCode");
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /**
     * @param key the village
     * @param intent its journaled original break
     * @param residents the residents captured this pass, whose worlds are read
     * @param currentTick server tick
     * @return whether the break never happened and Core has forgotten it for the whole hold
     */
    boolean abandoned(final String key, final VillagerQuarryStore.BreakIntent intent, final List<VillagerResidentView> residents,
                      final long currentTick) {
        final World world = residents.stream().map(VillagerResidentView::world)
            .filter(candidate -> candidate != null && candidate.getUID().equals(intent.world())).findFirst().orElse(null);
        final var cell = intent.target();
        if (world == null || !NOT_FOUND.equals(this.receiptCode.apply(intent.request()))
            || !this.ground.key(world, cell.x(), cell.y(), cell.z()).filter(intent.beforeBlock()::equals).isPresent()) {
            this.since.remove(key);
            return false;
        }
        final Long first = this.since.putIfAbsent(key, currentTick);
        if (first == null || currentTick - first < HOLD_TICKS) {
            return false;
        }
        this.since.remove(key);
        return true;
    }
}
