package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerCaveWebScan} and {@link VillagerCaveCobwebs}: a cave web is given out only within the village's
 * radius and height band, among natural blocks, away from spawners and with a stand cell; a trip goes only by day, lit,
 * with no hostile near and on the block log's own answer; it walks in on a route that drops at most one block, cuts the
 * web with its sword, picks its string up and walks back to where it set out; a hostile, a failed way in or the day's
 * end sends it back; and with no answer from the block log nobody goes. Village protection is
 * read only for in-bounds webs at the end of a loaded scan, and remains current there.
 */
final class VillagerCaveCobwebsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 10, "armorer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    /** Blocks set by a test; stone below 64 and air from 64 up otherwise. */
    private final Map<String, String> blocks = new HashMap<>();
    private int lightLevel = 15;
    private boolean loaded = true;
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World w, final int x, final int z) {
            return Optional.of(63);
        }

        @Override
        public Optional<String> key(final World w, final int x, final int y, final int z) {
            if (!loaded) {
                return Optional.empty();
            }
            return Optional.of(VillagerCaveCobwebsTest.this.blocks.getOrDefault(x + "," + y + "," + z, y < 64 ? "minecraft:stone" : "minecraft:air"));
        }
    };

    /** A web in a little cave at 20,58,0, its stand cell at 21,58,0, the cave's mouth open to the sky above the stand cell. */
    private void cave() {
        this.blocks.put("20,58,0", VillagerCaveWebScan.COBWEB);
        for (int y = 58; y < 64; y++) {
            this.blocks.put("21," + y + ",0", "minecraft:air");
        }
    }

    /** Serves the bounded pages between two ordinary work checks without changing their adoption deadline. */
    private void readChunk(VillagerCaveWebScan scan) {
        while (scan.pending("village-a")) scan.readPage("village-a", VillagerCaveSurveySchedule.PAGE_COLUMNS);
    }

    private VillagerCaveWebScan scanned() {
        final VillagerCaveWebScan scan = new VillagerCaveWebScan(this.ground, w -> true);
        for (int step = 0; step < 200; step++) {
            scan.step("village-a", this.world.world(), 8, 64, 0, village -> (x, z) -> false, 0L);
            readChunk(scan);
        }
        return scan;
    }

    @Test
    void incompleteUnloadedAndOutOfBoundsWebScansDoNotReadVillageProtection() {
        final var scan = new VillagerCaveWebScan(ground, w -> true);
        final var trips = trips(scan);
        final var protectionReads = new ArrayList<String>();
        trips.keptClear(village -> {
            protectionReads.add(village);
            return (x, z) -> false;
        });
        blocks.put("68,64,0", VillagerCaveWebScan.COBWEB);
        blocks.put("8,40,0", VillagerCaveWebScan.COBWEB);
        loaded = false;
        tick(trips, 0);
        readChunk(scan);
        assertTrue(protectionReads.isEmpty(), "the first unreadable chunk remains pending");
        loaded = true;
        for (int column = 1; column <= 81; column++) {
            tick(trips, column * VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
            readChunk(scan);
        }
        tick(trips, 82 * VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
        assertTrue(protectionReads.isEmpty(), "all candidate webs were outside the radius or height band");
        assertTrue(scan.webs("village-a").isEmpty());
    }

    @Test
    void theLastChunkChecksAllCandidateWebsWithOneCurrentVillageProtectionRead() {
        final var scan = new VillagerCaveWebScan(ground, w -> true);
        final var trips = trips(scan);
        final var protectedX = new HashSet<>(Set.of(8));
        final var protectionReads = new ArrayList<String>();
        final var testedX = new ArrayList<Integer>();
        trips.keptClear(village -> {
            protectionReads.add(village);
            final var atDecision = Set.copyOf(protectedX);
            return (x, z) -> {
                testedX.add(x);
                return atDecision.contains(x);
            };
        });
        blocks.put("8,64,0", VillagerCaveWebScan.COBWEB);
        blocks.put("9,64,2", VillagerCaveWebScan.COBWEB);
        blocks.put("10,64,4", VillagerCaveWebScan.COBWEB);
        blocks.put("11,64,6", VillagerCaveWebScan.COBWEB);
        blocks.put("12,64,8", VillagerCaveWebScan.COBWEB);
        // At this village centre the scan covers nine by nine chunk columns, nearest first.
        for (int column = 0; column < 81; column++) {
            tick(trips, column * VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
            readChunk(scan);
        }
        assertTrue(protectionReads.isEmpty(), "all five webs were seen in an early chunk");
        assertTrue(scan.webs("village-a").isEmpty());
        protectedX.clear();
        protectedX.add(10);
        blocks.put("11,65,6", "minecraft:oak_planks");
        blocks.remove("12,64,8");
        tick(trips, 81 * VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
        assertEquals(List.of("village-a"), protectionReads);
        assertEquals(List.of(8, 9, 10, 11), testedX);
        assertEquals(List.of(new VillagerCaveWebScan.Web(8, 64, 0, 9, 64, 0),
            new VillagerCaveWebScan.Web(9, 64, 2, 10, 64, 2)), scan.webs("village-a"));
        tick(trips, 82 * VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
        assertEquals(1, protectionReads.size(), "a completed pass has already made its decision");
    }

    @Test
    void aWebIsGivenOutOnlyInBoundsAmongNaturalBlocksAwayFromSpawners() {
        this.cave();
        assertEquals(List.of(new VillagerCaveWebScan.Web(20, 58, 0, 21, 58, 0)), this.scanned().webs("village-a"));

        this.blocks.put("20,58,1", "minecraft:oak_planks");
        assertTrue(this.scanned().webs("village-a").isEmpty(), "a plank beside it: somebody built there");
        this.blocks.remove("20,58,1");
        this.blocks.put("30,50,0", VillagerCaveWebScan.SPAWNER);
        assertTrue(this.scanned().webs("village-a").isEmpty(), "a spawner within sixteen");
        this.blocks.remove("30,50,0");
        this.blocks.put("20,58,0", "minecraft:stone");
        this.blocks.put("20,40,0", VillagerCaveWebScan.COBWEB);
        this.blocks.put("21,40,0", "minecraft:air");
        this.blocks.put("21,41,0", "minecraft:air");
        assertTrue(this.scanned().webs("village-a").isEmpty(), "twenty-four below the village: outside its band");
    }

    private VillagerCaveCobwebs trips(final VillagerCaveWebScan scan) {
        final VillagerCaveCobwebs trips = new VillagerCaveCobwebs(this.core.navigation, this.core.worldActions, this.core.inventory,
            this.core.perception, this.core.survey, this.core.outcomes(), this.core.workOutcomes(), scan,
            (w, x, y, z) -> OptionalInt.of(this.lightLevel), java.time.Instant::now, Logger.getLogger("test"));
        trips.gatherFor(view -> true);
        return trips;
    }

    private void tick(final VillagerCaveCobwebs trips, final long tick) {
        trips.tick(tick, VillagerResidentViews.capture(tick, this.guard), Set.of(), Set.of());
    }

    @Test
    void aTripWalksInOnARouteThatDropsOneCutsPicksUpAndWalksBack() {
        this.cave();
        this.core.perception.hostiles = List.of();
        this.core.inventory.carry(this.guard.actorId(), "minecraft:stone_sword", 1);
        this.world.time(1_000L);
        final VillagerCaveCobwebs trips = this.trips(this.scanned());
        trips.gatherFor(view -> VillagerRuntimeHost.needsGatheredString(false, true, 3));
        this.tick(trips, 1L);
        assertEquals(1, this.core.survey.activityRequests.size(), "the block log is asked about the web first");
        this.tick(trips, 2L);
        final NavigationRequest in = this.core.navigation.submissions.getLast();
        assertEquals(21.5D, in.target().x(), 0.01D);
        assertEquals(1.0D, in.constraints().maxSafeDropBlocks(), 0.0D, "every step one a body can walk back up");
        assertFalse(in.constraints().allowBlockBreaking());
        assertEquals(Set.of(this.guard.actorId()), trips.activeActorIds());
        assertEquals(0, this.core.inventory.snapshotReads.getOrDefault(this.guard.actorId(), 0),
            "sending a sword bearer reads quantities only");

        this.core.navigation.arrive(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 3L);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertFalse(this.core.worldActions.last().approach(), "it stands there already");
        assertEquals(Optional.of(new ai.epic.core.api.inventory.ItemKey("minecraft:stone_sword")), this.core.worldActions.last().carriedItem());
        assertTrue(this.core.inventory.aggregateReads.getOrDefault(this.guard.actorId(), 0) >= 2, "once to send it, once to cut");
        final var original = this.core.worldActions.last();
        assertTrue(original.trackBreakDrops());
        final var drop = new ai.epic.core.api.world.WorldActionDrop(java.util.UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.guard.snapshot()).orElseThrow(),
            original.target().worldId(), VillagerWebString.STRING, 1);
        this.core.inventory.droppedItems.add(VillagerWebString.STRING);
        this.core.worldActions.completeBreak(List.of(drop));
        this.tick(trips, 4L);
        assertEquals(1, this.core.inventory.pickups.size(), "it picks its string up itself");
        final var pickup = this.core.inventory.pickups.getLast();
        assertEquals(Optional.of(drop.entityId()), pickup.exactItemEntity());
        assertEquals(Optional.of(original.requestId()), pickup.breakOrigin());
        assertEquals(1, pickup.maximumAmount());
        this.core.inventory.failPickup("item_out_of_reach");
        this.tick(trips, 5L);
        this.tick(trips, 24L);
        assertEquals(1, this.core.inventory.pickups.size(), "a drifting original gets one settling interval");
        this.tick(trips, 25L);
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(pickup, this.core.inventory.pickups.getLast(), "retry selects the original drop and break");
        final var request = trips.pendingStringPickup(this.guard.villageKey()).orElseThrow();
        this.core.inventory.committing = true;
        trips.tick(26L, VillagerResidentViews.capture(26L, this.guard), Set.of(this.guard.villageKey()), Set.of());
        assertEquals(Optional.of(request), trips.pendingStringPickup(this.guard.villageKey()));
        assertEquals(1, this.core.navigation.submissions.size(), "no return walk while the original string is committing");
        this.core.inventory.completePickup(1);
        this.tick(trips, 27L);
        final NavigationRequest back = this.core.navigation.submissions.getLast();
        assertEquals(this.guard.position().getBlockX() + 0.5D, back.target().x(), 0.01D, "back to where it set out");
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 28L);
        assertTrue(trips.activeActorIds().isEmpty());
    }

    @Test
    void aWebCutWithNoStringLeavesMatchingLooseStringAndWalksBack() {
        this.cave();
        this.core.perception.hostiles = List.of();
        this.core.inventory.carry(this.guard.actorId(), "minecraft:stone_sword", 1);
        this.world.time(1_000L);
        final var trips = this.trips(this.scanned());
        this.tick(trips, 1);
        this.tick(trips, 2);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 3);
        final var original = this.core.worldActions.last();
        this.core.inventory.droppedItems.add(VillagerWebString.STRING);
        this.core.worldActions.completeBreak(List.of(new ai.epic.core.api.world.WorldActionDrop(java.util.UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.guard.snapshot()).orElseThrow(),
            original.target().worldId(), new ai.epic.core.api.inventory.ItemKey("minecraft:cobweb"), 1)));
        this.tick(trips, 4);
        assertEquals(0, this.core.inventory.pickupsAsked);
        assertEquals(2, this.core.navigation.submissions.size(), "empty-handed gatherer starts the return walk");
    }

    @Test
    void aWayInCoreCannotWalkWithinOneBlockOfDropRestsTheWebAndWalksBack() {
        // villagers-review on the design (6): a web reachable only by a two- or three-block drop is refused.
        this.cave();
        this.core.perception.hostiles = List.of();
        this.core.inventory.carry(this.guard.actorId(), "minecraft:stone_sword", 1);
        this.world.time(1_000L);
        final VillagerCaveCobwebs trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        this.tick(trips, 2L);
        final int walks = this.core.navigation.submissions.size();
        this.core.navigation.fail(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 3L);
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "walked back to where it set out");
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 4L);
        this.tick(trips, 4L + VillagerCaveCobwebs.CHECK_PERIOD_TICKS);
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "the web rests: nobody is sent again the same day");
    }

    @Test
    void aHostileNearOrTheDaysEndSendsItBackAndNoTripGoesDarkLateOrUnasked() {
        this.cave();
        this.core.inventory.carry(this.guard.actorId(), "minecraft:stone_sword", 1);
        this.world.time(1_000L);
        this.core.perception.hostiles = List.of();
        this.lightLevel = 4;
        VillagerCaveCobwebs trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        assertTrue(this.core.survey.activityRequests.isEmpty(), "too dark: nobody goes");

        this.lightLevel = 15;
        this.world.time(VillagerCaveCobwebs.START_BEFORE_TICK);
        trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        assertTrue(this.core.survey.activityRequests.isEmpty(), "too late in the day");

        this.world.time(1_000L);
        this.core.survey.activityRefusal = "block_log_unavailable";
        trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        assertTrue(trips.activeActorIds().isEmpty(), "no block log: nobody goes");
        this.core.survey.activityRefusal = null;

        trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        this.tick(trips, 2L);
        final int walks = this.core.navigation.submissions.size();
        this.core.perception.hostiles = List.of(new ai.epic.core.api.perception.HostileSighting(UUID.randomUUID(), "minecraft:zombie",
            new WorldPosition(this.world.worldId(), "minecraft:overworld", 15.0D, 60.0D, 0.0D, 0.0F, 0.0F)));
        this.tick(trips, 3L);
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "a hostile near: walked back at once");
        assertEquals(this.guard.position().getBlockX() + 0.5D, this.core.navigation.submissions.getLast().target().x(), 0.01D);
    }

    @Test
    void aWayInTurningDarkOrABodyUnseenAPassStillEndsInAWalkBack() {
        // villagers-review on ccb8d67: two dark readings at the body send it back; a body unseen a pass is owed its walk back.
        this.cave();
        this.core.perception.hostiles = List.of();
        this.core.inventory.carry(this.guard.actorId(), "minecraft:stone_sword", 1);
        this.world.time(1_000L);
        VillagerCaveCobwebs trips = this.trips(this.scanned());
        this.tick(trips, 1L);
        this.tick(trips, 2L);
        int walks = this.core.navigation.submissions.size();
        this.lightLevel = 3;
        this.tick(trips, 3L);
        assertEquals(walks, this.core.navigation.submissions.size(), "one dark reading: on");
        this.tick(trips, 4L);
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "two: walked back");
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.guard.actorId()).getLast());
        this.tick(trips, 5L);
        this.lightLevel = 15;

        trips = this.trips(this.scanned());
        this.tick(trips, 100_000L);
        this.tick(trips, 100_001L);
        walks = this.core.navigation.submissions.size();
        assertEquals(Set.of(this.guard.actorId()), trips.activeActorIds(), "on its way in");
        trips.tick(100_002L, VillagerResidentViews.capture(100_002L), Set.of(), Set.of());
        assertTrue(trips.activeActorIds().isEmpty(), "unseen: the trip is dropped");
        this.tick(trips, 100_003L);
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "seen and free again: walked back");
        assertEquals(this.guard.position().getBlockX() + 0.5D, this.core.navigation.submissions.getLast().target().x(), 0.01D);
    }
}
