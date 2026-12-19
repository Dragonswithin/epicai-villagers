package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.RouteMutationAuthorization;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPerchExit} against Core fakes, the resident standing on a 3 by 3 roof: nobody is
 * read before two of its walks have failed with no route; then a roof four up sends it to the landing by a walk
 * that may spend fall damage and may change no block, and its arrival ends the perch; one driven by another owner
 * has that ended first and is not walked; with too little health it waits and no walk is asked; a roof seven up
 * waits for a block to stand on, and with cobblestone in its pockets is sent with leave to place and none to
 * break; a water landing asks no stable support; a drop or stair Core ends twice without arriving gives way to the stair up or a day's wait; and ground with
 * a way on clears the count and is left alone. The ascent controls distinguish
 * adjacent natural ore from protected construction and check the exact mutation grant.
 */
final class VillagerPerchExitTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 10, "stone_mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final ActorId id = this.mason.actorId();
    private final int x = this.mason.position().getBlockX();
    private final int feet = this.mason.position().getBlockY();
    private final int z = this.mason.position().getBlockZ();
    private final Map<ItemKey, Integer> pockets = new HashMap<>();
    private final List<ActorId> released = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private double health = 20.0D;
    private Optional<ai.epic.core.api.state.ActorPose> pose=Optional.of(ai.epic.core.api.state.ActorPose.STANDING);
    /** How far below the roof's top the ground lies. */
    private int roofHeight = 4;
    private boolean roof = true;
    /** What the roof is made of: sandstone, a building's; stone, a ledge of natural ground. */
    private String roofBlock = "minecraft:sandstone";
    /** Whether a cliff of stone rises east of the roof, its top {@link #cliffTop} plus one above the resident's feet. */
    private boolean cliff = false;
    /** The cliff's highest stone block, above the resident's feet. */
    private int cliffTop = 2;
    /** Whether one block beside the resident's feet, on the roof's far side, is natural sandstone. */
    private boolean sandstoneBeside = false;
    private boolean copperBeside = false;
    /** Whether a pond cut two deep into the ground rings the roof out to four blocks, its shore beyond. */
    private boolean pond = false;
    /** Whether the cliff face within reach has a closed two-high slot cut at five and six above the feet: a ledge. */
    private boolean ledge = false;
    private final VillagerPerchExit exit = new VillagerPerchExit(
        this.core.navigation, this.core.outcomes(), (blockWorld, bx, by, bz) -> Optional.of(this.block(bx, by, bz)),
        actorId -> OptionalDouble.of(this.health), actorId -> this.pose, view -> 6.0D, actorId -> this.pockets, Instant::now, Logger.getLogger("test"));

    VillagerPerchExitTest() {
        this.core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.NAVIGATION), this.exit::onEvent);
        this.exit.releaseFromAPerch(this.released::add);
        Logger.getLogger("test").addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                VillagerPerchExitTest.this.logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    /** A 3 by 3 roof under the resident, its walls solid to the ground {@link #roofHeight} below the roof's top; or flat ground. */
    private String block(final int bx, final int by, final int bz) {
        if (!this.roof) {
            return by < this.feet ? "minecraft:stone" : "minecraft:air";
        }
        if (this.copperBeside && bx == this.x - 1 && by == this.feet - 1 && bz == this.z) {
            return "minecraft:copper_ore";
        }
        if (this.sandstoneBeside && bx == this.x - 1 && by == this.feet - 1 && bz == this.z) {
            return "minecraft:sandstone";
        }
        if (this.cliff && this.ledge && bx <= this.x + 3 && Math.abs(bz - this.z) <= 3
            && (by == this.feet + 5 || by == this.feet + 6)) {
            return "minecraft:air";
        }
        if (this.cliff && bx >= this.x + 2) {
            return by <= this.feet + this.cliffTop ? "minecraft:stone" : "minecraft:air";
        }
        final boolean house = Math.abs(bx - this.x) <= 1 && Math.abs(bz - this.z) <= 1;
        if (this.pond && !house && Math.max(Math.abs(bx - this.x), Math.abs(bz - this.z)) <= 4
            && (by == this.feet - this.roofHeight - 1 || by == this.feet - this.roofHeight - 2)) {
            return "minecraft:water";
        }
        return by < this.feet - this.roofHeight || house && by < this.feet ? this.roofBlock : "minecraft:air";
    }

    private void failWalks(final int count) {
        for (int walk = 0; walk < count; walk++) {
            this.core.events.publish(CoreEventKind.NAVIGATION, this.id, UUID.randomUUID().toString(), "navigation_failed_no_route");
        }
    }

    private void tick(final long tick, final Set<ActorId> busy) {
        this.exit.tick(tick, VillagerResidentViews.capture(tick, this.mason), busy);
    }

    @Test
    void afterTwoFailedWalksAResidentOnARoofIsWalkedDownByOneDeeperDrop() {
        this.failWalks(1);
        this.tick(1L, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty(), "one failed walk is no reason to read it");
        this.failWalks(1);
        this.tick(1L + VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of(this.id));
        assertEquals(Set.of(this.id), this.exit.perchedActorIds());
        assertEquals(List.of(this.id), this.released, "what another owner began with it is ended first");
        assertTrue(this.core.navigation.requests.isEmpty());

        this.tick(1L + 2 * VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertEquals(this.feet - 4.0D, request.target().y(), "the ground four below");
        assertTrue(request.constraints().spendFallDamage());
        assertFalse(request.constraints().allowBlockBreaking() || request.constraints().allowBlockPlacement()
            || request.constraints().allowEmergencyTerrainEscape());
        assertTrue(request.arrival().requireStableSupport(), "a dry landing is stood on");
        assertEquals(Set.of(this.id), this.exit.activeActorIds());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("stands on a perch at") && line.contains("(9 places, lowest edge 4 blocks up)")
            && line.contains("it drops 4 at") && line.contains("which costs about 1 of its 20 health")), this.logged.toString());

        this.core.navigation.arrive(this.core.navigation.requests.keySet().iterator().next());
        this.tick(2L + 2 * VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("is down at")), this.logged.toString());
    }

    @Test
    void aBodyStandingStillLongEnoughIsReadThoughNoWalkFailed() {
        // Live 2026-11-15: after a restart Margaret was asked no walk and handed nothing, and stood on her ledge.
        this.tick(1L, Set.of());
        this.tick(1L + VillagerPerchExit.STILL_TICKS / 2, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty(), "not yet still long enough");
        this.tick(1L + VillagerPerchExit.STILL_TICKS, Set.of());
        assertEquals(Set.of(this.id), this.exit.perchedActorIds());
    }

    @Test
    void crawlingOrUnreadPoseCannotAcquireAStandingPerchWithoutAnyFailedWalk() {
        // Actual Louisa/Petra: native CRAWLING, Core idle/no route, but a standing-perch holder.
        this.pose=Optional.of(ai.epic.core.api.state.ActorPose.CRAWLING);
        this.tick(1L,Set.of());this.tick(1L+VillagerPerchExit.STILL_TICKS,Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());assertTrue(this.core.navigation.submissions.isEmpty());
        this.pose=Optional.empty();this.failWalks(2);
        this.tick(2L+VillagerPerchExit.STILL_TICKS+VillagerPerchExit.CHECK_PERIOD_TICKS,Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());assertTrue(this.core.navigation.submissions.isEmpty());
    }

    @Test
    void crawlingReleasesAnUnsubmittedWaitingPerchEvenWhenReturningHome() {
        this.roofHeight=7;this.failWalks(2);this.tick(1L,Set.of());
        assertEquals(Set.of(this.id),this.exit.perchedActorIds());assertTrue(this.exit.activeActorIds().isEmpty());
        this.pose=Optional.of(ai.epic.core.api.state.ActorPose.CRAWLING);
        final var homeward=new VillagerResidentView(this.mason.resident(),this.mason.snapshot(),this.mason.world(),
            this.mason.position(),VillagerDailyPhase.RETURNING_HOME,false,this.mason.villageKey(),this.mason.villageCenter());
        this.exit.tick(1L+VillagerPerchExit.CHECK_PERIOD_TICKS,VillagerResidentViews.capture(2L,homeward),Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());assertTrue(this.core.navigation.submissions.isEmpty());
        assertTrue(this.released.isEmpty(),"no native rescue/preemption is requested");
    }

    @Test
    void aPoseChangeKeepsTheExactAlreadyAdmittedRouteUntilItsOutcome() {
        this.failWalks(2);this.tick(1L,Set.of());
        final var id=this.core.navigation.requests.keySet().iterator().next();
        this.pose=Optional.of(ai.epic.core.api.state.ActorPose.CRAWLING);
        this.tick(1L+VillagerPerchExit.CHECK_PERIOD_TICKS,Set.of());
        assertEquals(Set.of(this.id),this.exit.activeActorIds());assertEquals(Set.of(this.id),this.exit.perchedActorIds());
        assertEquals(1,this.core.navigation.submissions.size());assertTrue(this.core.navigation.cancelled.isEmpty());
        this.core.navigation.fail(id);
        this.tick(1L+2L*VillagerPerchExit.CHECK_PERIOD_TICKS,Set.of());
        assertTrue(this.exit.activeActorIds().isEmpty());assertTrue(this.exit.perchedActorIds().isEmpty());
        assertEquals(1,this.core.navigation.submissions.size());
    }

    @Test
    void actualLowPotNicheNeverEntersTheStandingBlockHeuristic() {
        // the test server retained keys: feet71.375 on pot, TOP slab underside72.5 =>1.125 clearance.
        // This is a pose/admission fixture, not a native collision or escape simulation.
        final Map<String,String> cells=Map.of("-766,70,670","minecraft:cut_sandstone",
            "-766,71,670","minecraft:potted_dead_bush","-766,72,670","minecraft:smooth_sandstone_slab",
            "-767,71,670","minecraft:smooth_sandstone","-765,71,670","minecraft:air",
            "-766,70,669","minecraft:sandstone_stairs","-766,70,671","minecraft:sandstone_stairs");
        final var reads=new java.util.concurrent.atomic.AtomicInteger();
        final var niche=new VillagerPerchExit(this.core.navigation,this.core.outcomes(),(world,x,y,z)->{
            reads.incrementAndGet();return Optional.ofNullable(cells.get(x+","+y+","+z));
        },actor->OptionalDouble.of(20),actor->Optional.of(ai.epic.core.api.state.ActorPose.CRAWLING),
            view->6,actor->Map.of(),Instant::now,Logger.getLogger("test"));
        final var resident=new VillagerResidentView(this.mason.resident(),this.mason.snapshot(),this.mason.world(),
            this.world.location(-765.485,71.375,670.492),VillagerDailyPhase.ACTIVE,false,this.mason.villageKey(),this.mason.villageCenter());
        niche.tick(1,VillagerResidentViews.capture(1,resident),Set.of());
        niche.tick(1+VillagerPerchExit.STILL_TICKS,VillagerResidentViews.capture(2,resident),Set.of());
        assertEquals(0,reads.get());assertTrue(niche.perchedActorIds().isEmpty());assertTrue(this.core.navigation.submissions.isEmpty());
    }

    @Test
    void groundStoodOnStillIsReadOnceAndLeftAlone() {
        this.roof = false;
        this.tick(1L, Set.of());
        this.tick(1L + VillagerPerchExit.STILL_TICKS, Set.of());
        this.tick(1L + VillagerPerchExit.STILL_TICKS + VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());
        assertTrue(this.core.navigation.requests.isEmpty());
    }

    @Test
    void handOversRefusedForWantOfAStanceReadABodyThatAsksNoWalk() {
        // Live 2026-11-15: Margaret asked no walk on her ledge, and every hand-over to her was refused.
        this.exit.unreachable(this.id);
        this.tick(1L, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty(), "one refusal is no reason to read it");
        this.exit.unreachable(this.id);
        this.tick(1L + VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(Set.of(this.id), this.exit.perchedActorIds());
    }

    @Test
    void withTooLittleHealthItWaitsAndSaysWhatItNeeds() {
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertEquals(Set.of(this.id), this.exit.perchedActorIds());
        assertTrue(this.core.navigation.requests.isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("would cost 1 of its 6 health; it waits, and needs 1 more health")),
            this.logged.toString());
        // Mended, it is looked at again and goes.
        this.health = 12.0D;
        this.tick(1L + VillagerPerchExit.AFTER_FAILURE_TICKS, Set.of());
        assertEquals(1, this.core.navigation.requests.size());
    }

    @Test
    void aStarvingBodyOnALedgeOfNaturalGroundDigsAStairUpWhenTheDropWouldCostTooMuch() {
        // Minds, as director, 2026-11-15: Margaret starved on a lone path block six up a cliff face; Core's climb-out
        // cuts steps up, never down (core-opus), so she digs up to the cliff top.
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertTrue(request.constraints().allowBlockBreaking() && request.constraints().allowBlockPlacement(), "it digs its way");
        assertFalse(request.constraints().spendFallDamage(), "and falls no more than the safe drop");
        assertEquals(this.feet + 3.0D, request.target().y(), "to the cliff's top");
        assertFalse(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:cobblestone"), "no village's blocks");
        assertTrue(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:stone"));
        // the maintainer's word, held to every errand: "just don't break the house or paths". Snowy villages build with snow blocks.
        assertFalse(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:dirt_path"), "never a path");
        assertFalse(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:snow_block"), "never a snow block");
        assertTrue(request.target().x() >= this.x + 2, request.target().toString());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("so it digs a stair up to the ground at")), this.logged.toString());
    }

    @Test
    void aLedgeDeepInARavineDigsAStairUpToTheRimWithCoresWholeChangeBudget() {
        // Live 2026-11-23 on the test server: four Stonefield residents on ravine ledges 10 to 14 below its rim only waited.
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.cliffTop = 12;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertEquals(this.feet + 13.0D, request.target().y(), "to the rim");
        assertEquals(RouteMutationAuthorization.MAXIMUM_CHANGED_BLOCKS, request.routeMutation().orElseThrow().maximumChangedBlocks());
    }

    @Test
    void aLedgeHigherInTheSameWallIsPassedOverForTheRim() {
        // Live 2026-11-23 on the test server: Penelope waited because every column's lowest standing place was another ledge.
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.ledge = true;
        this.cliffTop = 12;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertEquals(this.feet + 13.0D, request.target().y(), "to the rim, not the ledge at five");
    }

    @Test
    void aShoreWhoseLandingIsWaterEndsAStairButADryLedgeDoesNot() {
        // Live 2026-11-23 on the test server: the only ground within reach above the ravine ledges was a lake shore strip.
        assertTrue(VillagerPerchExit.stairGoal(VillagerPerch.Read.WAY_ON));
        assertTrue(VillagerPerchExit.stairGoal(new VillagerPerch.Read(true, 6, 2,
            Optional.of(new VillagerPerch.Landing(0, 62, 0, 2, true)), Optional.empty())));
        assertFalse(VillagerPerchExit.stairGoal(new VillagerPerch.Read(true, 6, 5,
            Optional.of(new VillagerPerch.Landing(0, 59, 0, 5, false)), Optional.empty())));
        assertFalse(VillagerPerchExit.stairGoal(new VillagerPerch.Read(true, 6, 9, Optional.empty(), Optional.empty())));
    }

    @Test
    void naturalSandstoneBesideALedgeStillLetsItDigUpButASandstoneFloorDoesNot() {
        // Live 2026-11-23 on the test server: William, two under the lake shore, had natural sandstone beside him.
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.sandstoneBeside = true;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertTrue(request.routeMutation().isPresent(), this.logged.toString());
        assertFalse(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:sandstone"), "and is never broken");
    }

    @Test
    void groundBeyondTheStairsRiseIsNotDugFor() {
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.cliffTop = VillagerPerchExit.RISE_BLOCKS + 2;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertTrue(this.core.navigation.requests.values().stream().noneMatch(request -> request.routeMutation().isPresent()),
            this.logged.toString());
    }

    @Test
    void adjacentCopperDoesNotVetoAnAscentOrGrantOreBreaking() {
        this.roofBlock = "minecraft:diorite";
        this.cliff = true;
        this.copperBeside = true;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertEquals(1, this.core.navigation.requests.size(), this.logged.toString());
        final var grant = this.core.navigation.requests.values().iterator().next().routeMutation().orElseThrow();
        assertFalse(grant.breakableBlocks().contains("minecraft:copper_ore"));
    }

    @Test
    void adjacentCopperRecordedAsConstructionStillVetoesAscent() {
        this.roofBlock = "minecraft:diorite";
        this.cliff = true;
        this.copperBeside = true;
        this.health = 6.5D;
        final var copper = new ai.epic.core.api.world.BlockCoordinate(this.x - 1, this.feet - 1, this.z);
        this.exit.ownBlocks(world -> Optional.of(Set.of(copper)));
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), this.logged.toString());
    }

    @Test
    void aPerchStairProtectsTheExactBarricadeAndCanBreakUnownedStone() {
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.health = 6.5D;
        final var barricade = new ai.epic.core.api.world.BlockCoordinate(this.x + 2, this.feet, this.z);
        this.exit.ownBlocks(world -> Optional.of(Set.of(barricade)));
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        final var grant = request.routeMutation().orElseThrow();
        assertTrue(grant.breakableBlocks().contains("minecraft:stone"));
        assertEquals(Set.of(barricade), grant.exclusions().orElseThrow().cells());
    }

    @Test
    void aBodyOnARoofDigsNothing() {
        // A roof is somebody's building: with too little health it waits, cliff or none.
        this.cliff = true;
        this.health = 6.5D;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertTrue(this.core.navigation.requests.isEmpty());
    }

    @Test
    void aRoofSevenUpWaitsForABlockAndWithOneIsSentWithLeaveToPlace() {
        final var frame = new ai.epic.core.api.world.BlockCoordinate(this.x + 1, this.feet - 7, this.z);
        this.exit.ownBlocks(world -> Optional.of(Set.of(frame)));
        this.roofHeight = 7;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertTrue(this.core.navigation.requests.isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("none within 6: it waits, and needs a block to stand on")), this.logged.toString());

        this.pockets.put(new ItemKey("minecraft:cobblestone"), 3);
        this.tick(1L + VillagerPerchExit.AFTER_FAILURE_TICKS, Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertTrue(request.constraints().spendFallDamage() && request.constraints().allowBlockPlacement());
        assertFalse(request.constraints().allowBlockBreaking(), "a roof is somebody's building");
        final var grant = request.routeMutation().orElseThrow();
        assertEquals(Set.of(frame), grant.exclusions().orElseThrow().cells());
        assertFalse(grant.mayBreak());
    }

    /** Fails the one way down now running and passes the rest that follows a failed try; @return the tick after it */
    private long failRunningWalk(final long tick) {
        this.core.navigation.fail(this.core.navigation.requestsFor(this.id).getLast());
        this.tick(tick, Set.of());
        return tick + VillagerPerchExit.AFTER_FAILURE_TICKS;
    }

    @Test
    void aWaterLandingAsksNoStableSupportSoCoreMayAdmitItsWaterStance() {
        // core-e5, 2026-11-28: Hope's two-deep water cell had no stance with stable support, goal_column_holds_no_stance.
        this.roofHeight = 5;
        this.pond = true;
        this.failWalks(2);
        this.tick(1L, Set.of());
        final NavigationRequest request = this.core.navigation.submissions.getLast();
        assertTrue(request.constraints().allowWater(), request.constraints().toString());
        assertFalse(request.arrival().requireStableSupport());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("into water, which costs it nothing")), this.logged.toString());
    }

    @Test
    void aDropCoreEndsTwiceWithoutArrivingIsFollowedByTheStairUp() {
        // Live 2026-11-28 on the test server: Hope, on lake-shore sand twelve below Firholt, was sent to the same water cell one
        // block off 36 times in two hours, each ended by Core with no route.
        this.roofBlock = "minecraft:stone";
        this.cliff = true;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertEquals(this.feet - 4.0D, this.core.navigation.submissions.getLast().target().y(), "first the drop");
        long tick = this.failRunningWalk(2L);
        this.tick(tick, Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "one failed drop is tried again");
        tick = this.failRunningWalk(tick + 1L);
        this.tick(tick, Set.of());
        final NavigationRequest stair = this.core.navigation.submissions.getLast();
        assertEquals(3, this.core.navigation.submissions.size());
        assertTrue(stair.constraints().allowBlockBreaking(), "a drop failed twice gives way to the stair up");
        assertEquals(this.feet + 3.0D, stair.target().y(), "to the cliff's top");
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("ended in Core without arriving 2 times: that drop fails, so it digs a stair up")),
            this.logged.toString());
    }

    @Test
    void aDropFailedTwiceWithNoStairOpenWaitsADayBeforeItIsTriedAgain() {
        this.failWalks(2);
        this.tick(1L, Set.of());
        long tick = this.failRunningWalk(2L);
        this.tick(tick, Set.of());
        tick = this.failRunningWalk(tick + 1L);
        for (long at = tick; at < tick + VillagerPerchExit.WAIT_SAID_TICKS - VillagerPerchExit.AFTER_FAILURE_TICKS;
            at += VillagerPerchExit.AFTER_FAILURE_TICKS) {
            this.tick(at, Set.of());
        }
        assertEquals(2, this.core.navigation.submissions.size(), "a roof is no stair; the failed drop is not asked again that day");
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("and no stair up is open; it waits, and tries that drop again after a day")),
            this.logged.toString());
        assertEquals(Set.of(this.id), this.exit.perchedActorIds(), "still nobody's errand while it waits");
        this.tick(tick + VillagerPerchExit.WAIT_SAID_TICKS, Set.of());
        assertEquals(3, this.core.navigation.submissions.size(), "a day on, the drop is tried once more");
    }

    @Test
    void groundWithAWayOnIsLeftAloneAndItsCountCleared() {
        this.roof = false;
        this.failWalks(2);
        this.tick(1L, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());
        assertTrue(this.core.navigation.requests.isEmpty());
        // Read once: one more failed walk does not bring another read, two do.
        this.roof = true;
        this.failWalks(1);
        this.tick(1L + VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        assertTrue(this.exit.perchedActorIds().isEmpty());
        this.failWalks(1);
        this.tick(1L + 2 * VillagerPerchExit.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(Set.of(this.id), this.exit.perchedActorIds());
    }
}
