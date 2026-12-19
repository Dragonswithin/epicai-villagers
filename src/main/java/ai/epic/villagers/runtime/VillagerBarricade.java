package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.SurveyedBuilding;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.World;

/**
 * One door's barricade record, shared by the owners that act on barricades: a gather building's raid
 * barricade ({@link VillagerDoorBarricade}), a home's night barricade ({@link VillagerHomeBarricades}),
 * and one found left standing ({@link VillagerLeftoverBarricades}). It holds the door's two cells, the
 * blocks placed in them as far as this record knows, the one request under way through
 * {@link VillagerBarricadeSteps} and what Core last answered, the walk that takes a placer out of the cells
 * ({@link #stepping}), and how long a placement blocked again waits ({@link #nextPlaceWait}). Its fields are read and written by those
 * owners on the server thread only; it lives in memory, so a restart forgets it and
 * {@link #left} reads such a door again from the world, keeping only the blocks
 * {@link VillagerBarricadeLedger} holds as placed by a resident.
 */
final class VillagerBarricade {
    final List<int[]> cells;
    final SurveyedBuilding building;
    final Map<String, String> placed = new HashMap<>();
    boolean raiding = true;
    long changedTick;
    boolean reportedEmpty;
    boolean reportedWaiting;
    /** Whether a home shut with one block, its placer carrying no second, has been said. */
    boolean reportedShort;
    UUID pending;
    int[] pendingCell;
    /** The world of the pending step's cell, for the ledger of what was placed. */
    java.util.UUID pendingWorld;
    ActorId actor;
    String actorName;
    long stepTick;
    long retryTick = Long.MIN_VALUE;
    String placing;
    /** The resident opening a barricade found by an unsurveyed home, which keeps at it. */
    ActorId opener;
    /** The village whose look found this barricade left standing ({@link VillagerLeftoverBarricades}); null for any other. */
    String leftoverOf;
    /** Steps Core refused or failed, and the last one's code, by which a leftover is given up. */
    int failures;
    String lastCode;
    /**
     * Whether its blocks were read from the world, not placed on this record: such a block may be
     * a player's, so its break asks Core to leave player-placed blocks alone (Core API 2.105).
     */
    boolean fromWorld;
    /**
     * Of a barricade read from the world, the cells the ledger holds as placed by a resident: their break is of the
     * village's own block, asked as one (live 2026-11-15, village 4: Graham's own log barricade, on the ledger, could not be
     * opened after a restart while it was broken as a block of unknown placement).
     */
    final java.util.Set<String> recorded = new java.util.HashSet<>();
    /** The resident that placed a home's barricade, which opens it in the morning when it can. */
    ActorId placer;
    /** Whether its last step that Core carried out broke a block. */
    boolean lastBroke;
    /** The walk that takes a placer standing in this door's cells one cell further inside, before it places; null for none. */
    ai.epic.core.api.navigation.NavigationRequestId stepping;
    /** That walk's resident and the tick it was asked. */
    ActorId stepper;
    long steppingTick;
    /** The resident whose walk further inside arrived, until a placement is accepted: one still in the cells is not walked again at once. */
    ActorId stepped;
    /** The wait after the last blocked placement, doubled by each further one; 0 once a placement is accepted. */
    long placeWait;
    /** What was last said to block a step here (Core's refusal code, or a body in the doorway), said once; null once a step is accepted. */
    String blockedSaid;

    VillagerBarricade(final List<int[]> cells, final SurveyedBuilding building, final long currentTick) {
        this.cells = new ArrayList<>(cells);
        this.building = building;
        this.changedTick = currentTick;
    }

    /**
     * @return how long a placement blocked again waits: {@link VillagerDoorBarricade#RETRY_TICKS} the first time, twice as
     *     long each further time, at most {@link VillagerDoorBarricade#PLACE_RETRY_LIMIT_TICKS}
     */
    long nextPlaceWait() {
        this.placeWait = this.placeWait == 0L ? VillagerDoorBarricade.RETRY_TICKS
            : Math.min(VillagerDoorBarricade.PLACE_RETRY_LIMIT_TICKS, this.placeWait * 2L);
        return this.placeWait;
    }

    /**
     * Whether its last step broke a block and another is still to be broken, within
     * {@link VillagerShutInHold#HOLD_TICKS} of that step: its breaker's drops wait for the rest of the door.
     */
    boolean opening(final long currentTick) {
        return this.actor != null && this.placing == null && this.lastBroke && !this.placed.isEmpty()
            && currentTick - this.stepTick < VillagerShutInHold.HOLD_TICKS;
    }

    /**
     * A home barricade a restart forgot (what was placed lives in memory only): its door cells that
     * hold one of {@link VillagerDoorBarricade#BLOCKS} or {@link VillagerDoorBarricade#FORMER_BLOCKS}, or dirt grown over
     * ({@link #barricadeBlock}), and that the ledger holds as placed by a resident ({@link VillagerBarricadeLedger#holds}) or
     * adopts as one standing from before it kept them ({@link VillagerBarricadeLedger#adopt}),
     * so a resident shut in at night opens them in the morning and nobody breaks the earth of a buried door. Its blocks
     * may be a player's ({@link #fromWorld}).
     */
    static VillagerBarricade left(
        final List<int[]> cells, final SurveyedBuilding house, final World world, final long currentTick, final VillagerBarricadeLedger ledger
    ) {
        final VillagerBarricade home = new VillagerBarricade(cells, house, currentTick);
        home.fromWorld = true;
        for (int[] cell : cells) {
            final String now = world.getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString();
            final boolean held = barricadeBlock(now) && ledger.holds(world.getUID(), cell, now);
            if (held || barricadeBlock(now) && ledger.adopt(world, cells, cell, now, currentTick)) {
                home.placed.put(index(cell), now);
                if (held) {
                    home.recorded.add(index(cell));
                }
            }
        }
        return home;
    }

    /** A dirt barricade block that grass has grown over in its lit doorway; broken by hand, it drops dirt again. */
    static final String GROWN_OVER = "minecraft:grass_block";

    /**
     * Whether a cell still holds the block placed there: the same block, or dirt grown over with grass (Minds' scout,
     * 2026-11-14: a dirt barricade in Annette's door turned to grass and was taken as gone, so it was never broken).
     */
    static boolean stillPlaced(final String placed, final String now) {
        return now.equals(placed) || "minecraft:dirt".equals(placed) && GROWN_OVER.equals(now);
    }

    /** Whether a block in a door cell is a barricade's: one a resident barricades with, an earlier build's, or dirt grown over. */
    static boolean barricadeBlock(final String key) {
        return GROWN_OVER.equals(key)
            || java.util.stream.Stream.concat(VillagerDoorBarricade.BLOCKS.stream(), VillagerDoorBarricade.FORMER_BLOCKS.stream())
                .anyMatch(block -> block.value().equals(key));
    }

    /** @return a cell as {@code x,y,z}, the key a door is kept under */
    static String index(final int[] cell) {
        return cell[0] + "," + cell[1] + "," + cell[2];
    }
}
