package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionKind;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerMutations}: a break of a block Villagers did not place asks Core to
 * leave a player's block alone and allows two changed blocks for a two-cell plant; a break of its
 * own recorded placement and every other action keep Core's strict constraints; and the two
 * provenance endings are told apart from other failures.
 */
final class VillagerMutationsTest {
    @Test
    void aBreakLeavesAPlayersBlockAloneAndOnlyATwoCellPlantChangesTwoBlocks() {
        final MutationConstraints tall = VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, "minecraft:tall_grass");
        assertEquals(2, tall.maximumChangedBlocks());
        assertTrue(tall.naturalBlocksOnly());
        final MutationConstraints log = VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, "minecraft:oak_log");
        assertEquals(new MutationConstraints(true, true, true, true, 1), log);
        assertEquals(new MutationConstraints(true, true, true, true, 3), VillagerMutations.forBreak(3));
    }

    @Test
    void otherActionsAndABreakOfItsOwnPlacementKeepStrictConstraints() {
        assertEquals(MutationConstraints.strictSingleBlock(),
            VillagerMutations.forAction(WorldActionKind.PLACE_BLOCK, "minecraft:tall_grass"));
        assertEquals(MutationConstraints.strictSingleBlock(),
            VillagerMutations.forAction(WorldActionKind.USE_ITEM_ON_BLOCK, "minecraft:dirt"));
        assertEquals(MutationConstraints.strictSingleBlock(),
            VillagerMutations.forOwnPlacement(WorldActionKind.BREAK_BLOCK, "minecraft:dirt"));
        assertFalse(VillagerMutations.forOwnPlacement(WorldActionKind.BREAK_BLOCK, "minecraft:tall_grass").naturalBlocksOnly());
    }

    @Test
    void tellsTheProvenanceEndingsFromOtherFailures() {
        assertTrue(VillagerMutations.playerPlaced("world_action_failed_player_placed"));
        assertTrue(VillagerMutations.provenanceUnknown("world_action_failed_block_provenance_unknown"));
        assertFalse(VillagerMutations.playerPlaced("world_action_failed_obstructed"));
        assertFalse(VillagerMutations.provenanceUnknown("world_action_failed_player_placed"));
        assertFalse(VillagerMutations.playerPlaced(null));
    }

    @Test
    void tellsCoresPauseForServerPressureFromAFailure() {
        assertTrue(VillagerMutations.paused("planning_paused_for_server_pressure"));
        assertTrue(VillagerMutations.paused("container_transfer_failed_approach_refused_planning_paused_for_server_pressure"));
        assertTrue(VillagerMutations.notYet("pickup_failed_planning_paused_for_server_pressure"));
        assertTrue(VillagerMutations.notYet("world_action_failed_block_provenance_unknown"));
        assertFalse(VillagerMutations.paused("villagers_paused"), "Villagers' own park is not Core's pause");
        assertFalse(VillagerMutations.paused("world_action_failed_approach_timed_out"));
        assertFalse(VillagerMutations.paused(null));
    }
}
