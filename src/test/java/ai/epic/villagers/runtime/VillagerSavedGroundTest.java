package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.BlockKeyFact;
import ai.epic.core.api.world.BlockKeyReadRequest;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.villagers.FakeSurvey;
import ai.epic.villagers.VillagerWorldFixture;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerSavedGround}: a loaded chunk is read from Paper at once; one nobody loaded is queued,
 * read through Core's ground and block-key reads on later ticks and then answered, with no chunk loaded; a column
 * with no save is unsaved and its blocks never natural; and a desert village whose pit candidates lie in chunks nobody
 * loaded learns from the saves that it has no dirt ground and sites a sand pit (Sandwall, 2026-11-14); and a cell a
 * resident waits on ({@link VillagerSavedGround#keyNow}) is read ahead of every scan cell queued before it.
 */
final class VillagerSavedGroundTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final FakeSurvey survey = new FakeSurvey();
    private final VillagerSavedGround ground = new VillagerSavedGround(this.survey, new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World groundWorld, final int x, final int z) {
            return Optional.of(70);
        }

        @Override
        public Optional<String> key(final World groundWorld, final int x, final int y, final int z) {
            return Optional.of("minecraft:stone");
        }
    });

    private void unloadAround(final int radiusChunks) {
        for (int cx = -radiusChunks; cx <= radiusChunks; cx++) {
            for (int cz = -radiusChunks; cz <= radiusChunks; cz++) {
                this.world.unloadedChunks.add(cx + "," + cz);
            }
        }
    }

    private static GroundColumnFact sand(final int x, final int z) {
        return new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(64), Optional.of("minecraft:sand"),
            GroundFluid.NONE, OptionalInt.empty(), Optional.empty());
    }

    @Test
    void readsALoadedChunkFromPaperAndOneNobodyLoadedFromItsSaveThroughCore() {
        final World at = this.world.world();
        assertEquals(Optional.of(70), this.ground.surface(at, 3, 3));
        assertEquals(Optional.of("minecraft:stone"), this.ground.key(at, 3, 70, 3));

        this.unloadAround(1);
        this.survey.ground = VillagerSavedGroundTest::sand;
        assertTrue(this.ground.surface(at, 3, 3).isEmpty(), "not read yet");
        assertTrue(this.ground.key(at, 3, 66, 3).isEmpty());
        this.ground.tick(1L);
        assertEquals(1, this.survey.groundRequests.size());
        assertEquals(1, this.survey.blockRequests.size());
        this.ground.tick(2L);
        assertEquals(Optional.of(64), this.ground.surface(at, 3, 3));
        assertEquals(Optional.of("minecraft:sand"), this.ground.key(at, 3, 64, 3), "the top is the ground Core read");
        assertEquals(Optional.of("minecraft:air"), this.ground.key(at, 3, 66, 3));
        assertFalse(this.ground.unsaved(at, 3, 3));

        this.ground.tick(2L + VillagerSavedGround.FRESH_TICKS);
        assertTrue(this.ground.surface(at, 3, 3).isEmpty(), "a read goes stale and is read again");
    }

    @Test
    void aCellAResidentWaitsOnIsReadBeforeEveryScanCellQueuedAheadOfIt() {
        // Live 2026-12-01 on the test server: four quarries waited whole windows on next cells Core read from the save at once.
        final World at = this.world.world();
        this.unloadAround(4);
        for (int i = 0; i < 300; i++) {
            this.ground.key(at, i % 60, 40 + i / 60, 7);
        }
        assertTrue(this.ground.keyNow(at, 3, 54, 9).isEmpty(), "not read yet");
        this.ground.tick(1L);
        assertTrue(this.survey.blockRequests.getFirst().cells()
            .contains(new ai.epic.core.api.world.BlockCoordinate(3, 54, 9)), "the waited-on cell goes in the first read");
        this.ground.tick(2L);
        assertTrue(this.ground.keyNow(at, 3, 54, 9).isPresent());

        // A waited-on cell Core found no save of is asked again at once, not left for FRESH_TICKS.
        this.survey.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.UNREAD, Optional.empty());
        this.ground.keyNow(at, 4, 54, 9);
        this.ground.tick(3L);
        this.ground.tick(4L);
        assertEquals(Optional.of(VillagerSavedGround.UNSAVED), this.ground.keyNow(at, 4, 54, 9));
        this.survey.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.DISK, Optional.of("minecraft:stone"));
        this.ground.tick(5L);
        this.ground.tick(6L);
        assertEquals(Optional.of("minecraft:stone"), this.ground.keyNow(at, 4, 54, 9));
    }

    @Test
    void aWaitedOnCellIsReadBeforeColumnReadsThatWouldTakeEverySlot() {
        // Live 2026-12-01 on the test server: a pit siting's column reads took Core's two read slots every tick while Greywell's
        // miner waited on its next cell.
        final World at = this.world.world();
        this.unloadAround(4);
        this.survey.readSlots = 2;
        for (int i = 0; i < 400; i++) {
            this.ground.surface(at, i % 60, i / 60);
        }
        this.ground.keyNow(at, 3, 54, 9);
        this.ground.tick(1L);
        assertEquals(1, this.survey.blockRequests.size(), "the waited-on cell takes a slot before the columns");
        this.ground.tick(2L);
        assertTrue(this.ground.keyNow(at, 3, 54, 9).isPresent());
    }

    @Test
    void aWaitedOnCellRefusedWhileEverySlotReadsKeepsItsPlaceAtTheHead() {
        // Live 2026-12-01 on the test server: refused while both slots read, the waited-on cell went to the tail behind scan cells.
        final World at = this.world.world();
        this.unloadAround(4);
        this.survey.readSlots = 2;
        this.survey.reading = true;
        final int scan = BlockKeyReadRequest.MAXIMUM_CELLS * 4;
        for (int i = 0; i < scan; i++) {
            this.ground.key(at, i % 60, 40 + i / 3600, (i / 60) % 60);
        }
        this.ground.tick(1L);
        assertEquals(2, this.survey.blockRequests.size(), "scan reads hold both slots");
        this.ground.keyNow(at, 3, 54, 9);
        this.ground.tick(2L);
        assertEquals(2, this.survey.blockRequests.size(), "refused while both slots read");
        this.survey.reading = false;
        this.ground.tick(3L);
        assertTrue(this.survey.blockRequests.get(2).cells().contains(new BlockCoordinate(3, 54, 9)),
            "the first slot freed reads the waited-on cell");
    }

    @Test
    void aReadCoreNoLongerKnowsIsReadAgainAndATickSendsFewReads() {
        // Core, 2026-12-01: it keeps its newest 256 finished reads, so a read evicted before its poll answers NOT_FOUND.
        final World at = this.world.world();
        this.unloadAround(4);
        this.ground.keyNow(at, 3, 54, 9);
        this.survey.evicted = true;
        this.ground.tick(1L);
        this.ground.tick(2L);
        this.survey.evicted = false;
        this.ground.tick(3L);
        this.ground.tick(4L);
        assertEquals(Optional.of("minecraft:air"), this.ground.keyNow(at, 3, 54, 9), "read again after Core forgot it");

        final int before = this.survey.blockRequests.size();
        for (int i = 0; i < BlockKeyReadRequest.MAXIMUM_CELLS * 40; i++) {
            this.ground.key(at, i % 60, 10 + i / 3600, (i / 60) % 60);
        }
        this.ground.tick(5L);
        assertEquals(VillagerSavedGround.SENDS_PER_TICK, this.survey.blockRequests.size() - before, "a tick sends few reads");
    }

    @Test
    void whileABlockIsWaitedOnHowTheReadsStandIsSaidOnceAMinute() {
        final World at = this.world.world();
        this.unloadAround(4);
        final List<String> said = new java.util.ArrayList<>();
        this.ground.say(said::add);
        this.survey.readSlots = 0;
        this.ground.keyNow(at, 3, 54, 9);
        this.ground.tick(VillagerSavedGround.SAY_TICKS);
        this.ground.tick(VillagerSavedGround.SAY_TICKS + 1);
        assertEquals(1, said.size(), said.toString());
        assertTrue(said.getFirst().contains("first 3,54,9 (queued at 0)"), said.getFirst());
        assertTrue(said.getFirst().contains("block ground_reads_saturated"), said.getFirst());
    }

    @Test
    void aColumnWithNoSaveIsUnsavedAndItsBlocksAreNeverNatural() {
        final World at = this.world.world();
        this.unloadAround(1);
        this.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.UNREAD, OptionalInt.empty(), Optional.empty(),
            GroundFluid.NONE, OptionalInt.empty(), Optional.empty());
        this.survey.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.UNREAD, Optional.empty());
        this.ground.surface(at, 5, 5);
        this.ground.key(at, 5, 64, 5);
        this.ground.tick(1L);
        this.ground.tick(2L);
        assertTrue(this.ground.surface(at, 5, 5).isEmpty());
        assertTrue(this.ground.unsaved(at, 5, 5));
        assertEquals(Optional.of(VillagerSavedGround.UNSAVED), this.ground.key(at, 5, 64, 5));
        assertFalse(ai.epic.villagers.mining.VillagerDirtPitLayout.natural(VillagerSavedGround.UNSAVED));
    }

    @Test
    void oneColumnObservationPerPitCellPreservesPendingUnsavedAndFreshTops() {
        this.unloadAround(10);
        final int[] chunkChecks = {0};
        final World counted = (World) java.lang.reflect.Proxy.newProxyInstance(
            World.class.getClassLoader(), new Class<?>[] {World.class}, (proxy, method, args) -> {
                if (method.getName().equals("isChunkLoaded")) {
                    chunkChecks[0]++;
                }
                return method.invoke(this.world.world(), args);
            });
        final VillagerDirtPitSites sites = new VillagerDirtPitSites(this.ground);
        final var around = new VillagerDirtPitSites.Around(List.of(), List.of(), List.of(), Set.of());
        final String pending = "24 candidates not refused: 24 not read yet";
        final String other = "24 candidates not refused: 0 not read yet, 24 not topped by sand alone";
        this.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.UNREAD,
            OptionalInt.empty(), Optional.empty(), GroundFluid.NONE, OptionalInt.empty(), Optional.empty());
        assertTrue(sites.choose(counted, 0, 0, 48, Optional.empty(), around).why().orElseThrow().startsWith(pending));
        final int initialChecks = chunkChecks[0];
        this.ground.tick(1);
        this.ground.tick(2);
        assertEquals(600, this.survey.groundRequests.stream().mapToInt(req -> req.columns().size()).sum());
        chunkChecks[0] = 0;
        assertTrue(sites.choose(counted, 0, 0, 48, Optional.empty(), around).why().orElseThrow().startsWith(other));
        final int unsavedChecks = chunkChecks[0];

        this.ground.tick(VillagerSavedGround.FRESH_TICKS + 2);
        this.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(64),
            Optional.of("minecraft:stone"), GroundFluid.NONE, OptionalInt.empty(), Optional.empty());
        assertTrue(sites.choose(counted, 0, 0, 48, Optional.empty(), around).why().orElseThrow().startsWith(pending));
        this.ground.tick(VillagerSavedGround.FRESH_TICKS + 3);
        this.ground.tick(VillagerSavedGround.FRESH_TICKS + 4);
        chunkChecks[0] = 0;
        assertTrue(sites.choose(counted, 0, 0, 48, Optional.empty(), around).why().orElseThrow().startsWith(other));
        assertEquals(List.of(600, 600, 600), List.of(initialChecks, unsavedChecks, chunkChecks[0]));
        assertTrue(this.survey.blockRequests.isEmpty());
    }

    @Test
    void twoOrdinaryPitCensusesPrepareOnlyCertifiedSavedSquaresBetweenDutyTicks() {
        this.unloadAround(24);
        final int[] chunkChecks = {0};
        final World world = (World) java.lang.reflect.Proxy.newProxyInstance(
            World.class.getClassLoader(), new Class<?>[] {World.class}, (proxy, method, args) -> {
                if (method.getName().equals("isChunkLoaded")) chunkChecks[0]++;
                return method.invoke(this.world.world(), args);
            });
        this.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.DISK,
            OptionalInt.of(64), Optional.of("minecraft:stone"), GroundFluid.NONE, OptionalInt.empty(), Optional.empty());
        final var sites = new VillagerDirtPitSites(this.ground);
        final var around = new VillagerDirtPitSites.Around(List.of(), List.of(), List.of(), Set.of());
        final var villages = new java.util.LinkedHashMap<String, VillagerResidentCapture.Village>();
        villages.put("east", new VillagerResidentCapture.Village("east", world, new Location(world, 0, 64, 0), List.of()));
        villages.put("west", new VillagerResidentCapture.Village("west", world, new Location(world, -160, 64, 0), List.of()));
        final long[] now = {0};
        final var scheduled = new java.util.TreeMap<Long, Runnable>();
        final var surveys = new VillagerPitSurfaceSurveys(this.ground, (delay, task) -> {
            long due = now[0] + delay;
            scheduled.put(due, task);
            return () -> scheduled.remove(due, task);
        }, () -> now[0], w -> w == world);
        for (var village : villages.values()) {
            sites.choose(world, village.center().getBlockX(), 0, 48, Optional.empty(), around, surveys, village.key(), 0);
        }
        assertEquals(1200, chunkChecks[0], "both first searches read all 24 original five-by-five squares");
        this.ground.tick(1);
        this.ground.tick(2);
        int pages = 0;
        int preparedChecks = 0;
        for (now[0] = 10; now[0] < 200; now[0]++) {
            if (now[0] % 10 == 0) surveys.admit(now[0], villages);
            var task = scheduled.remove(now[0]);
            if (task == null) continue;
            int before = chunkChecks[0];
            task.run();
            int checks = chunkChecks[0] - before;
            if (checks == 0) continue;
            assertTrue(now[0] % 10 == 2 || now[0] % 10 == 7);
            assertTrue(checks <= 32, "at most eight squares, each covering at most four chunks");
            pages++;
            preparedChecks += checks;
        }
        assertEquals(6, pages, "48 complete squares prepared in separate bounded pages");
        chunkChecks[0] = 0;
        for (var village : villages.values()) {
            var choice = sites.choose(world, village.center().getBlockX(), 0, 48, Optional.empty(), around,
                surveys, village.key(), 200);
            assertTrue(choice.why().orElseThrow().startsWith("24 candidates not refused: 0 not read yet, 24 not topped by sand alone"));
        }
        int dueChecks = chunkChecks[0];
        System.out.println("Pit surface chunk checks for two 24-square searches: first=1200, preparation="
            + preparedChecks + ", due=" + dueChecks + ", pages=" + pages);
        assertEquals(preparedChecks, dueChecks, "actual current native chunk checks repeat for every adopted square");
        assertTrue(dueChecks >= 48 && preparedChecks + dueChecks <= 384, "includes preparation and original-due validation");
        assertTrue(this.survey.blockRequests.isEmpty());
        now[0] = 300;
        surveys.admit(now[0], villages);
        var late = List.copyOf(scheduled.values());
        surveys.suspend();
        assertTrue(scheduled.isEmpty());
        for (var task : late) task.run();
        assertEquals(dueChecks, chunkChecks[0]);
    }

    @Test
    void newlyLoadedExpiredOrResetPitSquaresLoseTheirEvidence() {
        this.unloadAround(3);
        this.survey.ground = VillagerSavedGroundTest::sand;
        World world = this.world.world();
        for (int x = -2; x < 3; x++) {
            for (int z = -2; z < 3; z++) this.ground.readSurface(world, x, z);
        }
        this.ground.tick(1);
        this.ground.tick(2);
        var saved = this.ground.savedSquare(world, -2, -2, 5).orElseThrow();
        assertTrue(saved.current().getAsBoolean());
        this.world.unloadedChunks.remove("-1,0");
        assertFalse(saved.current().getAsBoolean(), "loading one of the four covered chunks requires native terrain");
        assertEquals(new VillagerQuarrySites.Ground.SurfaceBlock(70, "minecraft:stone"), this.ground.readSurface(world, -1, 0));
        this.world.unloadedChunks.add("-1,0");
        this.ground.tick(2 + VillagerSavedGround.FRESH_TICKS);
        assertFalse(saved.current().getAsBoolean());
        assertTrue(this.ground.savedSquare(world, -2, -2, 5).isEmpty());
        this.ground.stop();
        assertFalse(saved.current().getAsBoolean());
    }

    @Test
    void aDesertVillageNobodyWalkedRoundLearnsFromTheSavesThatItHasNoDirtAndSitesASandPit() {
        this.unloadAround(10);
        this.survey.ground = VillagerSavedGroundTest::sand;
        this.survey.blockKeys = cell -> new BlockKeyFact(cell, GroundReadSource.DISK,
            Optional.of(cell.y() > 64 ? "minecraft:air" : "minecraft:sand"));
        final VillagerDirtPitSites sites = new VillagerDirtPitSites(this.ground);
        final VillagerDirtPitSites.Around around = new VillagerDirtPitSites.Around(
            List.of(new VillagerDefendedArea(new Location(this.world.world(), 0.5D, 64, 0.5D), 48.0D, 24.0D)), List.of(), List.of(), Set.of());

        VillagerDirtPitSites.Choice choice = sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(), around);
        assertTrue(choice.site().isEmpty());
        assertTrue(choice.why().orElseThrow().contains(" not read yet"), choice.why().orElseThrow());
        for (long tick = 1L; tick < 400L && choice.site().isEmpty(); tick++) {
            this.ground.tick(tick);
            choice = sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(), around);
        }
        assertTrue(choice.site().isPresent(), "a site from the saves: " + choice.why());
        assertEquals("minecraft:sand", choice.top());
        assertEquals(64, choice.site().orElseThrow()[1]);
    }
}
