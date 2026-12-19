package ai.epic.villagers.runtime;

import ai.epic.core.api.world.*;
import ai.epic.villagers.FakeSurvey;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Public evidence pages describe candidate roots; only Core can certify native felling. Villages share one reading,
 * so a village with no captured tree is read before one with many. Wood demand only reorders hints within its village.
 * A village counts as surveyed once a reading of it is published, or when it was observed with nothing to read.
 */
final class VillagerTreeSurveyTest {
    final FakeSurvey core = new FakeSurvey();
    final UUID world = UUID.randomUUID();
    final Map<BlockCoordinate, String> blocks = new HashMap<>();
    final VillagerTreeSurvey survey = new VillagerTreeSurvey(core);

    VillagerTreeSurveyTest() {
        core.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.LIVE,
            Optional.of(blocks.getOrDefault(cell, "minecraft:air")));
    }

    void log(int x, int y, int z, String material) {
        blocks.put(new BlockCoordinate(x, y, z), material);
    }

    void start(VillagerTreeKind kind, int height) {
        survey.observe("village", world, "minecraft:overworld", List.of(),
            List.of(new VillagerTree(world, 0, 64, 0, kind, height, 0, 0)), 0);
        for (int tick = 0; tick < 150; tick++) {
            survey.tick(tick);
        }
    }

    @Test void noPageIsSentWhileAResidentWaitsOnABlockRead() {
        // Live 2026-12-01 on the test server: the survey's back-to-back pages kept Core's two block-read slots from a miner's next cell.
        final boolean[] waiting = {true};
        survey.yieldReads(() -> waiting[0]);
        log(0, 64, 0, "minecraft:oak_log");
        log(0, 63, 0, "minecraft:dirt");
        start(VillagerTreeKind.OAK, 1);
        assertTrue(core.blockRequests.isEmpty(), "no page while the block is waited on");
        waiting[0] = false;
        for (int tick = 150; tick < 300; tick++) {
            survey.tick(tick);
        }
        assertFalse(core.blockRequests.isEmpty());
        assertFalse(survey.candidates("village").isEmpty(), "read once the wait ended");
    }

    @Test void nativeBushCollarRequiresAllFiveObservedFaces() {
        log(0, 64, 0, "minecraft:jungle_log");
        log(0, 63, 0, "minecraft:dirt");
        log(0, 65, 0, "minecraft:oak_leaves");
        log(-1, 64, 0, "minecraft:oak_leaves");
        log(1, 64, 0, "minecraft:grass_block");
        log(0, 64, -1, "minecraft:oak_leaves");
        log(0, 64, 1, "minecraft:oak_leaves");
        start(VillagerTreeKind.JUNGLE, 1);
        assertTrue(survey.candidates("village").getFirst().covered());
        assertFalse(VillagerTreeSurvey.covered(new BlockCoordinate(0, 64, 0), Map.of()));
    }

    @Test void tallBranchedAcaciaIsReadBeyondTheFormerSixLogColumn() {
        for (int y = 64; y < 104; y++) {
            log(0, y, 0, "minecraft:acacia_log");
        }
        for (int x = 1; x <= 8; x++) {
            log(x, 100, 0, "minecraft:acacia_log");
        }
        log(0, 63, 0, "minecraft:dirt");
        start(VillagerTreeKind.ACACIA, 40);
        var candidate = survey.candidates("village").getFirst();
        assertEquals(48, candidate.topology().logs().size());
        assertTrue(candidate.topology().completeLoaded());
        assertEquals(Set.of(new BlockCoordinate(0, 64, 0)), candidate.root().bases());
        assertTrue(core.blockRequests.size() > 1);
        assertTrue(core.blockRequests.stream().allMatch(r -> r.cells().size() <= BlockKeyReadRequest.MAXIMUM_CELLS));
    }

    @Test void twoByTwoRootAliasesAreOneCandidateInsteadOfAdjacentTrunkRejection() {
        for (int x = 0; x < 2; x++) {
            for (int z = 0; z < 2; z++) {
                log(x, 63, z, "minecraft:podzol");
                for (int y = 64; y <= 80; y++) {
                    log(x, y, z, "minecraft:spruce_log");
                }
            }
        }
        start(VillagerTreeKind.SPRUCE, 17);
        var candidate = survey.candidates("village").getFirst();
        assertEquals(VillagerTreeBaseSurvey.Shape.TWO_BY_TWO, candidate.root().shape());
        assertEquals(4, candidate.root().bases().size());
        assertEquals(68, candidate.topology().logs().size());
        assertTrue(candidate.topology().completeLoaded());
    }

    @Test void unreadBranchFrontierNeverBecomesACompleteLoadedTree() {
        log(0, 64, 0, "minecraft:oak_log");
        log(0, 63, 0, "minecraft:dirt");
        var unread = new BlockCoordinate(1, 65, 0);
        core.blockKeys = cell -> cell.equals(unread)
            ? new BlockKeyFact(cell, GroundReadSource.UNREAD, Optional.empty())
            : new BlockKeyFact(cell, GroundReadSource.LIVE, Optional.of(blocks.getOrDefault(cell, "minecraft:air")));
        start(VillagerTreeKind.OAK, 1);
        var topology = survey.candidates("village").getFirst().topology();
        assertFalse(topology.completeLoaded());
        assertTrue(topology.missing().contains(unread));
    }

    @Test void savedDiskHintsRemainCandidatesRatherThanLoadedPermission() {
        log(0, 64, 0, "minecraft:oak_log");
        log(0, 63, 0, "minecraft:dirt");
        core.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.DISK,
            Optional.of(blocks.getOrDefault(cell, "minecraft:air")));
        start(VillagerTreeKind.OAK, 1);
        assertFalse(survey.candidates("village").getFirst().topology().completeLoaded());
    }

    @Test void elevatedMangroveIsAnUnconfirmedRootNetworkCandidateForCore() {
        log(0, 64, 0, "minecraft:mangrove_log");
        log(0, 63, 0, "minecraft:muddy_mangrove_roots");
        start(VillagerTreeKind.MANGROVE, 1);
        var candidate = survey.candidates("village").getFirst();
        assertTrue(candidate.topology().rootSupportUnknown().contains(candidate.root().first()));
        var choice = VillagerTreeBasePolicy.choose(world, "minecraft:overworld", List.of(candidate),
            (w, k, c) -> VillagerTreeBasePolicy.Protection.FREE, Set.of(), 0, 64, 0, 0, 0, false,
            Optional.of(new VillagerLogWaits.Demand("minecraft:mangrove_planks", List.of())));
        assertTrue(choice.chosen().isPresent());
        assertTrue(choice.needsNativeVerification());
    }

    @Test void removalAndWorldReplacementDiscardOldCandidateEvidence() {
        log(0, 64, 0, "minecraft:oak_log");
        log(0, 63, 0, "minecraft:dirt");
        start(VillagerTreeKind.OAK, 1);
        assertFalse(survey.candidates("village").isEmpty());
        survey.observe("village", UUID.randomUUID(), "minecraft:overworld", List.of(), List.of(), 200);
        assertTrue(survey.candidates("village").isEmpty());
        survey.retain(Set.of());
        assertTrue(survey.facts(world).isEmpty());
    }

    @Test void aVillageIsSurveyedOnceAReadingOfItIsPublishedOrItHasNothingToRead() {
        // Live 2026-11-29 on the test server: at each start relief by trader took both villages for treeless before a tree page.
        assertFalse(survey.surveyed("village"), "never observed");
        log(0, 64, 0, "minecraft:oak_log");
        log(0, 63, 0, "minecraft:dirt");
        survey.observe("village", world, "minecraft:overworld", List.of(),
            List.of(new VillagerTree(world, 0, 64, 0, VillagerTreeKind.OAK, 1, 0, 0)), 0);
        assertFalse(survey.surveyed("village"), "its seed waits to be read");
        survey.tick(0);
        assertTrue(survey.candidates("village").isEmpty());
        assertFalse(survey.surveyed("village"), "its reading is under way");
        for (int tick = 1; tick < 150; tick++) {
            survey.tick(tick);
        }
        assertEquals(1, survey.candidates("village").size());
        assertTrue(survey.surveyed("village"));

        survey.observe("desert", world, "minecraft:overworld", List.of(), List.of(), 0);
        assertTrue(survey.candidates("desert").isEmpty());
        assertTrue(survey.surveyed("desert"), "observed with no seed to read: it has no tree");
    }

    @Test void billSpeciesAdvancesWithinItsVillageWithoutTakingAnotherVillagesTurn() {
        survey.observe("Stonefield", world, "minecraft:overworld", List.of(), List.of(
            new VillagerTree(world, 0, 64, 0, VillagerTreeKind.ACACIA, 1, 0, 0),
            new VillagerTree(world, 2, 64, 0, VillagerTreeKind.OAK, 1, 2, 0),
            new VillagerTree(world, 4, 64, 0, VillagerTreeKind.OAK, 1, 4, 0)), 0);
        survey.observe("Other", world, "minecraft:overworld", List.of(),
            List.of(new VillagerTree(world, 6, 64, 0, VillagerTreeKind.BIRCH, 1, 6, 0)), 0);
        survey.woodRanks(village -> village.equals("Stonefield") ? Map.of("minecraft:oak_log", 1) : Map.of());

        survey.tick(0);
        assertEquals(List.of(new BlockCoordinate(2, 64, 0)), core.blockRequests.getFirst().cells());
        survey.tick(1);
        survey.tick(2);
        assertEquals(List.of(new BlockCoordinate(6, 64, 0)), core.blockRequests.get(1).cells());
    }

    @Test void aVillageWithNoTreeReadIsServedBeforeAVillageWithManySeedsQueuedFirst() {
        // Live 2026-11-22 on the test server: villages with hundreds of trees kept the shared line full and four villages,
        // Stonefield among them, never had a tree read, so their foresters never felled.
        final List<VillagerTree> big = new ArrayList<>();
        for (int x = 0; x < 40; x += 2) {
            log(x, 64, 0, "minecraft:oak_log");
            log(x, 63, 0, "minecraft:dirt");
            big.add(new VillagerTree(world, x, 64, 0, VillagerTreeKind.OAK, 1, x, 0));
        }
        log(500, 64, 500, "minecraft:oak_log");
        log(500, 63, 500, "minecraft:dirt");
        survey.observe("big", world, "minecraft:overworld", List.of(), big, 0);
        survey.observe("small", world, "minecraft:overworld", List.of(),
            List.of(new VillagerTree(world, 500, 64, 500, VillagerTreeKind.OAK, 1, 500, 500)), 0);
        int tick = 0;
        while (survey.candidates("big").isEmpty() && tick < 400) {
            survey.tick(tick++);
        }
        assertEquals(1, survey.candidates("big").size(), "the big village's first tree is read");
        while (survey.candidates("small").isEmpty() && tick < 400) {
            survey.tick(tick++);
        }
        assertEquals(1, survey.candidates("small").size());
        assertTrue(survey.candidates("big").size() < 3, "the small village is read before the big one's queue drains");
    }
}
