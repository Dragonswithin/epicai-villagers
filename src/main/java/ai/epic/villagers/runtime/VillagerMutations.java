package ai.epic.villagers.runtime;

import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionKind;
import java.util.Set;

/**
 * Chooses the mutation constraints of a resident's world action: Core's strict single-block ones,
 * widened to two changed blocks for breaking a block that stands in two cells, so a tall plant in a
 * quarry pit, a wall cell or a farm plot is cleared as a player's single break clears it (live
 * 2026-10-28: tall grass refused {@code changed_blocks_limit_exceeded} in a pit).
 *
 * <p>Every break of a block Villagers did not place itself on record carries
 * {@code naturalBlocksOnly} (the maintainer's rule, 2026-11-11: actors do not break what a player placed,
 * whatever the job; Core API 2.105 asks its block log before the dig): felling, harvesting,
 * gathering, clearing a doorway, a wall line, a farm plot or a ladder column, quarrying, removing a
 * block a repair replaces, and opening a barricade read from the world. Such a break ends
 * {@link #PLAYER_PLACED} for a player's block, which its owner then leaves alone, or
 * {@link #PROVENANCE_UNKNOWN} when Core cannot judge yet, which is tried again and is no failure.
 * Only a break of a block the owner placed and still holds on record skips the question
 * ({@link #forOwnPlacement}).</p>
 *
 * <p>It also names the one code that is never a failure for any request family, Core's pause for
 * server pressure ({@link #paused}), since the owners that follow breaks here are the ones that count
 * tries. Pure.</p>
 */
final class VillagerMutations {
    /** Natural blocks that stand in two cells and come down whole. */
    static final Set<String> TWO_CELL_PLANTS = Set.of(
        "minecraft:tall_grass", "minecraft:large_fern", "minecraft:sunflower", "minecraft:lilac",
        "minecraft:rose_bush", "minecraft:peony", "minecraft:tall_seagrass", "minecraft:pitcher_plant"
    );

    private VillagerMutations() {
    }

    /**
     * How long an owner leaves a block, cell, tree or door alone after Core said a player placed
     * what stands there, in ticks (an hour): the player's block stays until the player moves it.
     */
    static final long PLAYER_PLACED_REST_TICKS = 72_000L;
    /** How soon a break Core could not judge yet is tried again, in ticks. */
    static final long PROVENANCE_RETRY_TICKS = 200L;
    /** The ending Core gives a break of a block whose newest placement is a player's. */
    static final String PLAYER_PLACED = "player_placed";
    /** The ending Core gives a break whose block it could not judge yet (no answer from its block log). */
    static final String PROVENANCE_UNKNOWN = "block_provenance_unknown";
    /** What every code holds that Core gives for its pause of routine route planning under server pressure. */
    static final String PAUSED = "paused_for_server_pressure";

    /**
     * Picks the constraints for an action on a block Villagers did not place itself on record.
     *
     * @param kind the action
     * @param blockKey the block now in the target cell
     * @return strict single-block constraints; for a break, with {@code naturalBlocksOnly} set, and
     *     allowing two changed blocks to break a two-cell plant
     */
    static MutationConstraints forAction(final WorldActionKind kind, final String blockKey) {
        return kind == WorldActionKind.BREAK_BLOCK ? forBreak(TWO_CELL_PLANTS.contains(blockKey) ? 2 : 1) : MutationConstraints.strictSingleBlock();
    }

    /**
     * The constraints for breaking a block Villagers did not place itself on record: a player's
     * block is left standing.
     *
     * @param maximumChangedBlocks how many blocks the break may change
     * @return strict constraints with {@code naturalBlocksOnly} set
     */
    static MutationConstraints forBreak(final int maximumChangedBlocks) {
        final MutationConstraints strict = MutationConstraints.strictSingleBlock();
        return new MutationConstraints(strict.requireProtectionApproval(), true, strict.consumeOwnedMaterials(),
            strict.attributeToActor(), maximumChangedBlocks);
    }

    /**
     * Picks the constraints for an action on a block the owner placed itself and holds on record,
     * such as a barricade block placed this run: no provenance is asked, since it is known.
     *
     * @param kind the action
     * @param blockKey the block now in the target cell
     * @return strict single-block constraints, allowing two changed blocks to break a two-cell plant
     */
    static MutationConstraints forOwnPlacement(final WorldActionKind kind, final String blockKey) {
        final MutationConstraints strict = MutationConstraints.strictSingleBlock();
        if (kind != WorldActionKind.BREAK_BLOCK || !TWO_CELL_PLANTS.contains(blockKey)) {
            return strict;
        }
        return new MutationConstraints(strict.requireProtectionApproval(), strict.naturalBlocksOnly(),
            strict.consumeOwnedMaterials(), strict.attributeToActor(), 2);
    }

    /**
     * @param code a failed action's code
     * @return whether Core left the block standing because a player placed it
     */
    static boolean playerPlaced(final String code) {
        return code != null && code.contains(PLAYER_PLACED);
    }

    /**
     * @param code a failed action's code
     * @return whether Core could not judge whose block it is yet, so the break is to be tried again
     */
    static boolean provenanceUnknown(final String code) {
        return code != null && code.contains(PROVENANCE_UNKNOWN);
    }

    /**
     * Says whether Core refused or ended a request only because it has paused routine route planning for
     * server pressure: {@code planning_paused_for_server_pressure} on a refused submit, and
     * {@code <family>_failed_approach_refused_planning_paused_for_server_pressure} when a second approach
     * walk met the pause, or {@code actor_body_processing_suspended} while the cap deliberately
     * waits for a body. Such a try says nothing about the block, chest or place: no owner counts it as a
     * failure, strikes its target off or gives its work up for it; the work is asked again a little later
     * (the maintainer's controller, 2026-11-11: "a paused planner must never cost a try anywhere").
     *
     * @param code a refused submit's or failed request's code
     * @return whether the code names Core's pause
     */
    static boolean paused(final String code) {
        return code != null && (code.contains(PAUSED) || code.contains("actor_body_processing_suspended"));
    }

    /**
     * @param code a failed action's code
     * @return whether the action is to be tried again shortly with nothing counted against its target: Core
     *     could not judge whose block it is yet ({@link #provenanceUnknown}) or had paused ({@link #paused})
     */
    static boolean notYet(final String code) {
        return provenanceUnknown(code) || paused(code);
    }
}
