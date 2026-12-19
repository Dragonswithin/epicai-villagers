package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.control.BedAction;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDailyRhythmCoordinator} and its {@link VillagerBedEntries}: walk
 * home, directed bed entry and wake, re-entry after a damage wake, retries, pacing, a forgotten
 * Core status, bed-use gating, a body missing from the capture through the night entering its
 * bed once it is back, a miner away on a mountain trip left out of the pass, and a conversation hold cancelling a walk
 * home that is sent again after it.
 */
final class VillagerDailyRhythmCoordinatorTest {
    @Test
    void walksHomeAtDuskStandsByTheBedWithoutBedUseAndRisesAtDawn() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, new VillagerBedEntries(
            core.control, core.capabilities, core.state, Logger.getLogger("test")
        ), (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 1.5D, y, z + 0.5D));
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.ACTIVE);

        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of()).homeTripsStarted());

        final VillagerDailyRhythmCoordinator.RhythmSummary dusk = coordinator.tick(
            2L, capture(2L, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of()
        );
        assertEquals(1, dusk.homeTripsStarted());
        assertEquals(5.5D, core.navigation.submissions.getFirst().target().x());
        assertEquals(Set.of(baker.actorId()), coordinator.walkingHome());

        assertEquals(0, coordinator.tick(3L, capture(3L, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of()).bedEntries());
        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.activeActorIds().isEmpty());
        coordinator.tick(4L, capture(4L, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of());
        assertTrue(core.control.bedRequests.isEmpty());

        final VillagerDailyRhythmCoordinator.RhythmSummary dawn = coordinator.tick(
            5L, VillagerResidentViews.capture(5L, baker), Set.of(), Set.of()
        );
        assertEquals(1, dawn.wakes());
        assertTrue(core.control.bedRequests.isEmpty());
    }

    @Test
    void aMinerAwayOnAMountainTripWalksNeitherHomeNorToBedAndRisesOnceBack() {
        // "Mine underground safe over night and walk back home with what they got in the morning".
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds(core), (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView miner = baker(world, VillagerDailyPhase.ACTIVE);
        final java.util.concurrent.atomic.AtomicBoolean away = new java.util.concurrent.atomic.AtomicBoolean(true);
        coordinator.away(actorId -> away.get() && actorId.equals(miner.actorId()));

        assertEquals(0, coordinator.tick(1L, capture(1L, miner, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of()).homeTripsStarted());
        assertEquals(0, coordinator.tick(2L, capture(2L, miner, VillagerDailyPhase.SLEEPING), Set.of(), Set.of()).bedEntries());
        assertTrue(core.navigation.submissions.isEmpty(), "no walk home");
        assertTrue(core.control.bedRequests.isEmpty(), "no bed");
        away.set(false);
        assertEquals(1, coordinator.tick(3L, VillagerResidentViews.capture(3L, miner), Set.of(), Set.of()).wakes(),
            "back, its day is applied afresh");
    }

    @Test
    void entersTheOwnedBedSleepsAndWakesThroughDirectedBedUse() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);

        final VillagerDailyRhythmCoordinator.RhythmSummary night = coordinator.tick(
            1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of()
        );
        assertEquals(1, night.bedEntries());
        assertEquals(BedAction.ENTER, core.control.bedRequests.getFirst().action());
        assertEquals(4.5D, core.control.bedRequests.getFirst().bed().orElseThrow().x());
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());
        assertTrue(beds.holdsBody(baker.actorId()));
        assertFalse(coordinator.inBed(baker.actorId()));

        core.control.finishBed(core.control.lastBedRequestId(), ControlState.COMPLETED, "sleeping_in_bed");
        coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of());
        assertTrue(coordinator.inBed(baker.actorId()));
        assertTrue(coordinator.activeActorIds().isEmpty());

        final VillagerDailyRhythmCoordinator.RhythmSummary dawn = coordinator.tick(
            3L, capture(3L, baker, VillagerDailyPhase.ACTIVE), Set.of(), Set.of()
        );
        assertEquals(1, dawn.wakes());
        assertEquals(BedAction.WAKE, core.control.bedRequests.getLast().action());
        assertFalse(coordinator.inBed(baker.actorId()));
        assertFalse(beds.holdsBody(baker.actorId()));
    }

    @Test
    void aResidentWhoseBedIsNoHomeSpendsTheNightIndoorsAsAGuestAndAsksNoBed() {
        // Live 2026-11-15 on the new world: Wesley's bed lay in a room worldgen filled with dirt, so each night's bed entry
        // failed and he stood outside among monsters.
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);
        final Location hall = new Location(baker.world(), 40.5D, 64.0D, 40.5D);
        coordinator.guests(view -> List.of(new VillagerDailyRhythmCoordinator.GuestPlace(hall, "hall")), Logger.getLogger("test"));

        final VillagerDailyRhythmCoordinator.RhythmSummary night = coordinator.tick(
            1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of()
        );
        assertEquals(0, night.bedEntries());
        assertTrue(core.control.bedRequests.isEmpty(), "no bed of its own to lie in");
        assertEquals(40.5D, core.navigation.submissions.getLast().target().x(), "night found it away from its host's house");
        coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of());
        assertTrue(core.control.bedRequests.isEmpty(), "and none is retried");
    }

    @Test
    void aGuestCutOffFromOneGuestPlaceTriesTheNextAndOneCutOffFromAllStaysPut() {
        // Live 2026-11-15, b125579c: Wesley was cut off from his first guest place and backed off as from a home.
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds(core), (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.ACTIVE);
        final Location high = new Location(baker.world(), 40.5D, 73.0D, 40.5D);
        final Location low = new Location(baker.world(), -30.5D, 64.0D, 10.5D);
        coordinator.guests(view -> List.of(new VillagerDailyRhythmCoordinator.GuestPlace(high, "hall"),
            new VillagerDailyRhythmCoordinator.GuestPlace(new Location(baker.world(), 41.5D, 73.0D, 40.5D), "hall"),
            new VillagerDailyRhythmCoordinator.GuestPlace(low, "a bed")), Logger.getLogger("test"));
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        long tick = 2L;
        coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(40.5D, core.navigation.submissions.getLast().target().x(), "the first guest place");
        // No nearer, with water, and nowhere to dig out to: it passes over the first place.
        tick = this.failUntil(core, coordinator, baker, tick, () -> core.navigation.submissions.getLast().target().x() != 40.5D);
        assertEquals(-30.5D, core.navigation.submissions.getLast().target().x(),
            "cut off from the hall's first stance: past its other stance, which shares its way in, to the next, at once");
        tick = this.failUntil(core, coordinator, baker, tick, () -> false);
        final int asked = core.navigation.submissions.size();
        tick++;
        coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of());
        coordinator.tick(tick + VillagerBedEntries.RETRY_DELAY_TICKS, capture(tick, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of());
        assertEquals(asked, core.navigation.submissions.size(), "cut off from them all: nothing more is asked");
        assertTrue(core.control.bedRequests.isEmpty(), "and no bed");
    }

    @Test
    void aGuestDigsOutOnceANightAtMost() {
        // villagers-review on b3591cff: each guest place given the full dry, wet and dig sequence could dig out several times.
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds(core), (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.ACTIVE);
        coordinator.digOut(new VillagerDigOutGoal(new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(x == baker.position().getBlockX() + 2 && z == baker.position().getBlockZ() ? 64 : 65);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= this.surface(w, x, z).orElseThrow() ? "minecraft:dirt" : "minecraft:air");
            }
        }));
        coordinator.guests(view -> List.of(
            new VillagerDailyRhythmCoordinator.GuestPlace(new Location(baker.world(), 40.5D, 64.0D, 40.5D), "one"),
            new VillagerDailyRhythmCoordinator.GuestPlace(new Location(baker.world(), -30.5D, 64.0D, 10.5D), "two"),
            new VillagerDailyRhythmCoordinator.GuestPlace(new Location(baker.world(), 30.5D, 64.0D, -30.5D), "three")),
            Logger.getLogger("test"));
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        long tick = 2L;
        coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        for (int walk = 0; walk < 12; walk++) {
            tick = this.failUntil(core, coordinator, baker, tick, () -> false);
        }
        assertEquals(1L, core.navigation.submissions.stream().filter(request -> request.constraints().allowBlockBreaking()).count(),
            "one dig out tonight, then the other places are walked to dry and wet only");
        assertEquals(30.5D, core.navigation.submissions.getLast().target().x(), "the last place was still tried");
    }

    @Test
    void aStandBesideABedOverAChunksEdgeIsReadOnlyWhileThatChunkIsLoaded() {
        // villagers-review on b3591cff: a read in a chunk not loaded would load it on the server thread.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                world.set(x, 63, z, Material.OAK_PLANKS);
                world.set(x, 68, z, Material.OAK_PLANKS);
            }
        }
        world.set(0, 64, 0, Material.RED_BED);
        // East of the bed, solid to the roof: no stand there.
        for (int x = 0; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                for (int y = 64; y <= 67; y++) {
                    if (x != 0 || z != 0 || y > 65) {
                        world.set(x, y, z, Material.OAK_PLANKS);
                    }
                }
            }
        }
        assertTrue(VillagerDailyRhythmCoordinator.indoorsBeside(world.world(), 0, 64, 0).orElseThrow().getBlockX() < 0,
            "the only stands lie west, over the chunk's edge");
        world.unloadedChunks.add("-1,0");
        world.unloadedChunks.add("-1,-1");
        assertTrue(VillagerDailyRhythmCoordinator.indoorsBeside(world.world(), 0, 64, 0).isEmpty(), "not read while it is not loaded");
    }

    /** Fails the last walk home, no nearer, at most three times or until the condition holds; @return the tick reached */
    private long failUntil(final VillagerCoreApiFixture core, final VillagerDailyRhythmCoordinator coordinator,
        final VillagerResidentView baker, final long from, final java.util.function.BooleanSupplier done) {
        long tick = from;
        for (int walk = 0; walk < 3 && !done.getAsBoolean(); walk++) {
            final ai.epic.core.api.navigation.NavigationRequestId id = core.navigation.requestsFor(baker.actorId()).getLast();
            core.navigation.failures.put(id, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
            core.navigation.positions.put(id, ai.epic.villagers.VillagerCoreApiFixture.position(
                baker.position().getX(), baker.position().getY(), baker.position().getZ()));
            core.navigation.fail(id);
            tick++;
            coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        }
        return tick;
    }

    @Test
    void aGuestStandsIndoorsBesideItsNeighboursBedNotOutOfDoors() {
        // Live 2026-11-15, b125579c: the stand by a neighbour's bed was out on a bank, no shelter for a guest.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                world.set(x, 63, z, Material.OAK_PLANKS);
                if (x <= 0) {
                    world.set(x, 68, z, Material.OAK_PLANKS);
                }
            }
        }
        world.set(1, 64, 0, Material.RED_BED);
        final Location stand = VillagerDailyRhythmCoordinator.indoorsBeside(world.world(), 1, 64, 0).orElseThrow();
        assertTrue(stand.getBlockX() <= 0, "under the roof, not beside the bed out of doors");
        assertEquals(64, stand.getBlockY());
        for (int x = 8; x <= 12; x++) {
            for (int z = 8; z <= 12; z++) {
                world.set(x, 63, z, Material.GRASS_BLOCK);
            }
        }
        world.set(10, 64, 10, Material.RED_BED);
        assertTrue(VillagerDailyRhythmCoordinator.indoorsBeside(world.world(), 10, 64, 10).isEmpty(),
            "a bed out in the open has no stand indoors");
    }

    @Test
    void aGuestCannotUseAPotOrHollowFixtureAsItsIndoorFloor() {
        for (Material fixture : new Material[]{Material.FLOWER_POT, Material.POTTED_DEAD_BUSH,
            Material.DECORATED_POT, Material.CAULDRON, Material.BREWING_STAND, Material.LANTERN}) {
            var world = new VillagerWorldFixture();
            world.set(1, 63, 0, fixture);world.set(1, 67, 0, Material.OAK_PLANKS);
            assertTrue(VillagerDailyRhythmCoordinator.indoorsBeside(world.world(), 0, 64, 0).isEmpty(), fixture.toString());
        }
    }

    @Test
    void aResidentWhoseHomeWaitsForItsBarricadeStaysOutOfBedAWhile() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        coordinator.shutFirst(view -> open.get());
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);

        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of()).bedEntries());
        assertTrue(core.control.bedRequests.isEmpty(), "the barricade first");
        open.set(false);
        assertEquals(1, coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of()).bedEntries());

        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 6, "potter", ai.epic.villagers.api.VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false);
        open.set(true);
        coordinator.tick(3L, VillagerResidentViews.capture(3L, baker, potter), Set.of(), Set.of());
        assertEquals(1, core.control.bedRequests.size());
        coordinator.tick(3L + VillagerDailyRhythmCoordinator.BARRICADE_WAIT_TICKS, VillagerResidentViews.capture(4L, baker, potter),
            Set.of(), Set.of());
        assertEquals(2, core.control.bedRequests.size(), "a barricade that never comes waits no longer");
    }

    @Test
    void coresBedEntryEventsSettleTheNightWithoutAStatusRead() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.CONTROL), beds::onEvent);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);
        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 8, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker, potter), Set.of(), Set.of());
        assertEquals(baker.actorId(), core.control.bedRequests.getFirst().actorId());
        final java.util.Iterator<ControlRequestId> entries = core.control.bedStatuses.keySet().iterator();
        final ControlRequestId bakersEntry = entries.next();
        final ControlRequestId pottersEntry = entries.next();

        core.events.publish(CoreEventKind.CONTROL, baker.actorId(), bakersEntry.value().toString(), "bed_entry_completed");
        core.events.publish(CoreEventKind.CONTROL, potter.actorId(), pottersEntry.value().toString(), "bed_entry_failed_bed_approach_failed_no_route");

        assertTrue(coordinator.inBed(baker.actorId()));
        assertFalse(beds.holdsBody(potter.actorId()));
    }

    @Test
    void aSleeperWokenByDamageReturnsToBedOnceItsEpisodeIsOver() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.CONTROL), beds::onEvent);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        final ControlRequestId entry = core.control.lastBedRequestId();
        core.control.finishBed(entry, ControlState.COMPLETED, "sleeping_in_bed");
        coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of());
        assertTrue(coordinator.inBed(baker.actorId()));

        core.control.finishBed(entry, ControlState.COMPLETED, "woken_by_damage");
        core.events.publish(CoreEventKind.CONTROL, baker.actorId(), entry.value().toString(), "bed_woken_by_damage");
        assertFalse(coordinator.inBed(baker.actorId()));
        assertFalse(beds.holdsBody(baker.actorId()));

        final long later = core.events.published.getLast().serverTick() + VillagerBedEntries.RETRY_DELAY_TICKS;
        coordinator.tick(later, VillagerResidentViews.capture(later, baker), Set.of(), Set.of(baker.actorId()));
        assertEquals(1, core.control.bedRequests.size());

        coordinator.tick(later + 10L, VillagerResidentViews.capture(later + 10L, baker), Set.of(), Set.of());
        assertEquals(2, core.control.bedRequests.size());
        assertEquals(BedAction.ENTER, core.control.bedRequests.getLast().action());
    }

    @Test
    void retriesAFailedApproachUpToTheNightlyLimit() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);

        long tick = 1L;
        for (int attempt = 0; attempt < VillagerBedEntries.MAX_NIGHTLY_ATTEMPTS + 1; attempt++) {
            coordinator.tick(tick, VillagerResidentViews.capture(tick, baker), Set.of(), Set.of());
            if (core.control.bedRequests.size() > attempt) {
                core.control.finishBed(core.control.lastBedRequestId(), ControlState.FAILED, "bed_approach_failed_no_route");
            }
            tick += 1L;
            coordinator.tick(tick, VillagerResidentViews.capture(tick, baker), Set.of(), Set.of());
            tick += VillagerBedEntries.RETRY_DELAY_TICKS;
        }

        assertEquals(VillagerBedEntries.MAX_NIGHTLY_ATTEMPTS, core.control.bedRequests.size());
        assertFalse(coordinator.inBed(baker.actorId()));
    }

    @Test
    void aBodyMissingThroughTheNightEntersItsBedOnceItIsBack() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(baker.actorId()), Set.of());
        for (long tick = 2L; tick < 5L * VillagerBedEntries.RETRY_DELAY_TICKS; tick += VillagerBedEntries.RETRY_DELAY_TICKS) {
            coordinator.tick(tick, VillagerResidentViews.capture(tick), Set.of(), Set.of());
        }
        assertTrue(core.control.bedRequests.isEmpty());

        coordinator.tick(2_000L, VillagerResidentViews.capture(2_000L, baker), Set.of(), Set.of());
        assertEquals(1, core.control.bedRequests.size());
        assertEquals(BedAction.ENTER, core.control.bedRequests.getLast().action());
    }

    @Test
    void cancelsAWalkToBedStillRunningAtDawn() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.SLEEPING);
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        final ControlRequestId walk = core.control.lastBedRequestId();

        assertEquals(1, coordinator.tick(2L, capture(2L, baker, VillagerDailyPhase.ACTIVE), Set.of(), Set.of()).wakes());
        assertEquals(BedAction.WAKE, core.control.bedRequests.getLast().action());
        assertEquals(ControlState.FAILED, core.control.status(walk).value().orElseThrow().state(), "the wake ends the walk");
        assertTrue(coordinator.bedHeld().isEmpty(), "the body is no longer held");
    }

    @Test
    void aResidentCutOffFromHomeIsAskedWithWaterThenDiggingAllowedThenBacksOffAndAsksNoBed() {
        // Minds, as director, 2026-11-15: Stonewatch's Patrick stood on a lakeshore strip with a channel between him and
        // home, and Sandwall's Valerie in the top of her own stair two below the ground; a dry walk could only fail. The
        // stuck get out through the world: by a swim or a dig of their own.
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, new VillagerBedEntries(
            core.control, core.capabilities, core.state, Logger.getLogger("test")
        ), (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 40.5D, y, z + 0.5D));
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.ACTIVE);
        // The ground beside the body stands two above its feet, the top of a stair step's walls; one column, two across,
        // only one above them.
        coordinator.digOut(new VillagerDigOutGoal(new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(x == baker.position().getBlockX() + 2 && z == 0 ? 64 : 65);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= this.surface(w, x, z).orElseThrow() ? "minecraft:sand" : "minecraft:air");
            }
        }));
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        coordinator.tick(2L, capture(2L, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size());
        assertFalse(core.navigation.submissions.getLast().constraints().allowWater(), "the first walk home is dry");

        final ai.epic.core.api.navigation.NavigationRequestId dry = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(dry, ai.epic.core.api.navigation.NavigationFailureReason.PLANNING_LIMIT);
        core.navigation.positions.put(dry, ai.epic.villagers.VillagerCoreApiFixture.position(baker.position().getX(), 64.0D, 0.5D));
        core.navigation.fail(dry);
        coordinator.tick(3L, capture(3L, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(2, core.navigation.submissions.size(), "no nearer: asked once more");
        assertTrue(core.navigation.submissions.getLast().constraints().allowWater(), "with water allowed, so it may swim home");

        final ai.epic.core.api.navigation.NavigationRequestId wet = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(wet, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
        core.navigation.positions.put(wet, ai.epic.villagers.VillagerCoreApiFixture.position(baker.position().getX(), 64.0D, 0.5D));
        core.navigation.fail(wet);
        coordinator.tick(4L, capture(4L, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(3, core.navigation.submissions.size(), "no nearer swimming either: it digs out");
        final ai.epic.core.api.navigation.NavigationRequest dig = core.navigation.submissions.getLast();
        assertTrue(dig.constraints().allowBlockBreaking(), "with digging allowed");
        assertTrue(dig.routeMutation().isPresent(), "under Core's route mutation, which never breaks a player's block");
        assertEquals(List.of(baker.position().getBlockX() + 2 + 0.5D, 65.0D), List.of(dig.target().x(), dig.target().y()),
            "to the nearest ground above it, the lowest rise, not home");
        assertTrue(!dig.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:sandstone"),
            "never what villages are built of");

        final ai.epic.core.api.navigation.NavigationRequestId dug = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(dug, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
        core.navigation.positions.put(dug, ai.epic.villagers.VillagerCoreApiFixture.position(baker.position().getX(), 64.0D, 0.5D));
        core.navigation.fail(dug);
        coordinator.tick(5L, capture(5L, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(3, core.navigation.submissions.size(), "a third failure asks nothing more: it backs off");
        coordinator.tick(6L, capture(6L, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of());
        coordinator.tick(7L + VillagerBedEntries.RETRY_DELAY_TICKS, capture(7L, baker, VillagerDailyPhase.SLEEPING), Set.of(), Set.of());
        assertTrue(core.control.bedRequests.isEmpty(), "and no bed entry, whose approach would fail the same way, while it waits");
    }

    @Test
    void aResidentThatDugOutWalksHomeDryFromTheGroundAbove() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, new VillagerBedEntries(
            core.control, core.capabilities, core.state, Logger.getLogger("test")
        ), (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 40.5D, y, z + 0.5D));
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.ACTIVE);
        coordinator.digOut(new VillagerDigOutGoal(new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(65);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= 65 ? "minecraft:dirt" : "minecraft:air");
            }
        }));
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of());
        long tick = 2L;
        coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        for (int walk = 0; walk < 2; walk++) {
            final ai.epic.core.api.navigation.NavigationRequestId id = core.navigation.requestsFor(baker.actorId()).getLast();
            core.navigation.failures.put(id, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
            core.navigation.positions.put(id, ai.epic.villagers.VillagerCoreApiFixture.position(baker.position().getX(), 64.0D, 0.5D));
            core.navigation.fail(id);
            tick++;
            coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        }
        assertTrue(core.navigation.submissions.getLast().constraints().allowBlockBreaking(), "the dig out");
        core.navigation.arrive(core.navigation.requestsFor(baker.actorId()).getLast());
        tick++;
        coordinator.tick(tick, capture(tick, baker, VillagerDailyPhase.RETURNING_HOME), Set.of(), Set.of());
        assertEquals(4, core.navigation.submissions.size(), "out on the ground above, the walk home is asked again");
        final ai.epic.core.api.navigation.NavigationRequest home = core.navigation.submissions.getLast();
        assertTrue(!home.constraints().allowBlockBreaking() && !home.constraints().allowWater(), "dry, as ever");
        assertEquals(44.5D, home.target().x(), "home");
    }

    @Test
    void retriesTheWalkHomeWhenAnotherCoordinatorStillDrivesTheActor() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, new VillagerBedEntries(
            core.control, core.capabilities, core.state, Logger.getLogger("test")
        ), (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z));
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.RETURNING_HOME);

        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(baker.actorId()), Set.of()).homeTripsStarted());
        assertEquals(1, coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of()).homeTripsStarted());
    }

    @Test
    void aHoldCancelsTheWalkHomeAndItIsSentAgainOnceTheHoldEnds() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, new VillagerBedEntries(
            core.control, core.capabilities, core.state, Logger.getLogger("test")
        ), (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z));
        final VillagerResidentView baker = baker(world, VillagerDailyPhase.RETURNING_HOME);
        assertEquals(1, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of()).homeTripsStarted());

        assertTrue(coordinator.preempt(baker.actorId()));
        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.walkingHome().isEmpty());
        assertFalse(coordinator.preempt(baker.actorId()));
        assertEquals(0, coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(baker.actorId()), Set.of()).homeTripsStarted());
        assertEquals(1, coordinator.tick(3L, VillagerResidentViews.capture(3L, baker), Set.of(), Set.of()).homeTripsStarted());
    }

    @Test
    void pacesEntriesAndResolvesAForgottenStatusFromTheBodysPose() {
        final VillagerCoreApiFixture core = bedUse();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerBedEntries beds = beds(core);
        final VillagerDailyRhythmCoordinator coordinator = rhythm(core, beds, (kind, observedWorld, x, y, z) -> null);
        final VillagerResidentView[] sleepers = new VillagerResidentView[VillagerBedEntries.MAX_ENTRIES_PER_PASS + 2];
        for (int index = 0; index < sleepers.length; index++) {
            sleepers[index] = VillagerResidentViews.view(
                world, index * 2, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
            );
        }

        coordinator.tick(1L, VillagerResidentViews.capture(1L, sleepers), Set.of(), Set.of());
        assertEquals(VillagerBedEntries.MAX_ENTRIES_PER_PASS, core.control.bedRequests.size());
        coordinator.tick(2L, VillagerResidentViews.capture(2L, sleepers), Set.of(), Set.of());
        assertEquals(sleepers.length, core.control.bedRequests.size());

        final VillagerResidentView first = sleepers[0];
        final VillagerResidentView second = sleepers[1];
        final java.util.Iterator<ai.epic.core.api.control.ControlRequestId> oldest = core.control.bedStatuses.keySet().iterator();
        oldest.next();
        oldest.remove();
        oldest.next();
        oldest.remove();
        core.state.poses.put(first.actorId(), ai.epic.core.api.state.ActorPose.SLEEPING);
        coordinator.tick(3L, VillagerResidentViews.capture(3L, sleepers), Set.of(), Set.of());
        assertTrue(coordinator.inBed(first.actorId()));
        assertFalse(coordinator.inBed(second.actorId()));

        final long retry = 3L + VillagerBedEntries.RETRY_DELAY_TICKS;
        coordinator.tick(retry, VillagerResidentViews.capture(retry, sleepers), Set.of(), Set.of());
        assertEquals(sleepers.length + 1, core.control.bedRequests.size());
        assertEquals(second.actorId(), core.control.bedRequests.getLast().actorId());
    }


    @Test
    void guestUsesTemporaryNativeTargetAndAfterConsumptionOnlyRetriesAnActualNewSurface() {
        final var core=bedUse();
        final var world=new VillagerWorldFixture();
        final var beds=beds(core);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY,Set.of(CoreEventKind.CONTROL),beds::onEvent);
        final var coordinator=rhythm(core,beds,(kind,observedWorld,x,y,z)->null);
        final var guest=baker(world,VillagerDailyPhase.SLEEPING);
        final var target=new java.util.concurrent.atomic.AtomicReference<java.util.Optional<ai.epic.core.api.WorldPosition>>(
            java.util.Optional.of(VillagerCoreApiFixture.position(40,64,40)));
        coordinator.guests(view->List.of(new VillagerDailyRhythmCoordinator.GuestPlace(world.location(40.5,64,40.5),"host house")),Logger.getLogger("test"));
        coordinator.guestSleep(new VillagerDailyRhythmCoordinator.GuestSleep() {
            @Override public java.util.Optional<ai.epic.core.api.WorldPosition> bed(final VillagerResidentView view,final VillagerDailyRhythmCoordinator.GuestPlace place) {
                return target.get();
            }
            @Override public boolean claim(final ai.epic.core.api.actor.ActorId actor,final ai.epic.core.api.WorldPosition at) { return target.get().equals(java.util.Optional.of(at)); }
            @Override public void retain(final Set<ai.epic.core.api.actor.ActorId> held) { }
        });
        coordinator.tick(1,VillagerResidentViews.capture(1,guest),Set.of(),Set.of());
        assertEquals(40,core.control.bedRequests.getFirst().bed().orElseThrow().x());
        assertEquals(4,guest.resident().owner().bedX(),"guest surface never replaces the permanent home");
        final var entered=core.control.lastBedRequestId();
        core.control.finishBed(entered,ControlState.COMPLETED,"sleeping_in_bed");
        coordinator.tick(2,VillagerResidentViews.capture(2,guest),Set.of(),Set.of());
        core.control.finishBed(entered,ControlState.COMPLETED,"woken_by_damage");
        core.events.publish(CoreEventKind.CONTROL,guest.actorId(),entered.value().toString(),"bed_woken_by_damage");
        target.set(java.util.Optional.empty()); // Actual native single-use surface is gone.
        final long retry=core.events.published.getLast().serverTick()+VillagerBedEntries.RETRY_DELAY_TICKS+1;
        coordinator.tick(retry,VillagerResidentViews.capture(retry,guest),Set.of(),Set.of());
        assertEquals(1,core.control.bedRequests.size(),"no recreation, permanent-bed fallback or refund");
        target.set(java.util.Optional.of(VillagerCoreApiFixture.position(44,64,40)));
        coordinator.tick(retry+1,VillagerResidentViews.capture(retry+1,guest),Set.of(),Set.of());
        assertEquals(2,core.control.bedRequests.size());
        assertEquals(44,core.control.bedRequests.getLast().bed().orElseThrow().x());
    }

    @Test
    void missingOriginalBedWithClearAirAboveUsesTheRealGuestWalkAndNeverSubmitsBedAir() {
        var core = bedUse();
        var world = new VillagerWorldFixture();
        var resident = baker(world, VillagerDailyPhase.SLEEPING);
        var owner = resident.resident().owner();
        world.set(owner.bedX(), owner.bedY(), owner.bedZ(), org.bukkit.Material.AIR);
        world.set(owner.bedX(), owner.bedY() + 1, owner.bedZ(), org.bukkit.Material.AIR);
        var coordinator = rhythm(core, beds(core), (kind, observed, x, y, z) -> null);
        coordinator.nightHomes(view -> VillagerNightHomes.read(view.world(), view.resident().owner(), ignored -> {
            throw new AssertionError("the loaded physical home is already known empty");
        }));
        var inside = world.location(20.5, 64, 10.5);
        var available = new java.util.ArrayList<VillagerDailyRhythmCoordinator.GuestPlace>();
        coordinator.guests(view -> List.copyOf(available), Logger.getLogger("test"));
        coordinator.tick(1, VillagerResidentViews.capture(1, resident), Set.of(), Set.of());
        assertTrue(core.navigation.submissions.isEmpty(), "no safe guest destination yet");
        assertTrue(core.control.bedRequests.isEmpty(), "no permanent entry into the recorded air cell");
        available.add(new VillagerDailyRhythmCoordinator.GuestPlace(inside, "a known indoor neighbour"));
        coordinator.tick(2, VillagerResidentViews.capture(2, resident), Set.of(resident.actorId()), Set.of());
        assertTrue(core.navigation.submissions.isEmpty(), "a higher priority holder retains the resident");
        coordinator.tick(3, VillagerResidentViews.capture(3, resident), Set.of(), Set.of());
        coordinator.tick(4, VillagerResidentViews.capture(4, resident), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size());
        assertEquals(20.5, core.navigation.submissions.getFirst().target().x());
        assertTrue(core.control.bedRequests.isEmpty());
        assertTrue(coordinator.nightReport(resident.actorId(), 4).contains("rhythm_home=NEEDS_GUEST"));
    }

    @Test
    void temporaryStrawBedNeverBecomesAPermanentHomeAndAnUnreadableOriginalDefersNightWork() {
        var core = bedUse();
        var world = new VillagerWorldFixture();
        var resident = baker(world, VillagerDailyPhase.SLEEPING);
        var owner = resident.resident().owner();
        world.set(owner.bedX(), owner.bedY(), owner.bedZ(), org.bukkit.Material.STRAW_BED);
        assertEquals(VillagerNightHomes.Home.NEEDS_GUEST, VillagerNightHomes.read(world.world(), owner, ignored -> {
            throw new AssertionError("a straw bed cannot replace the permanent home");
        }));
        world.set(owner.bedX(), owner.bedY(), owner.bedZ(), org.bukkit.Material.RED_BED);
        world.set(owner.bedX(), owner.bedY() + 1, owner.bedZ(), org.bukkit.Material.AIR);
        var coordinator = rhythm(core, beds(core), (kind, observed, x, y, z) -> null);
        coordinator.nightHomes(view -> VillagerNightHomes.read(view.world(), owner, ignored ->
            ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "bed_not_loaded", "Native half is unavailable")));
        coordinator.tick(1, VillagerResidentViews.capture(1, resident), Set.of(), Set.of());
        assertTrue(core.control.bedRequests.isEmpty());
        assertTrue(core.navigation.submissions.isEmpty());
        assertTrue(coordinator.nightReport(resident.actorId(), 1).contains("rhythm_home=UNKNOWN"));
    }

    @Test
    void standingInTheClosedDoorBesideTheIndoorTargetDoesNotCountAsBeingInside() {
        var core = bedUse();
        var world = new VillagerWorldFixture();
        var resident = baker(world, VillagerDailyPhase.SLEEPING);
        var coordinator = rhythm(core, beds(core), (kind, observed, x, y, z) -> null);
        var threshold = resident.position();
        world.set(threshold.getBlockX(), threshold.getBlockY(), threshold.getBlockZ(), org.bukkit.Material.JUNGLE_DOOR);
        var inside = threshold.clone().add(0, 0, 1);
        var arrivals = new java.util.ArrayList<String>();
        var log = new Logger("guest-arrival-test", null) {
            @Override public void info(String message) { arrivals.add(message); }
        };
        coordinator.guests(view -> List.of(new VillagerDailyRhythmCoordinator.GuestPlace(inside, "hall")), log);
        coordinator.tick(1, VillagerResidentViews.capture(1, resident), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size(), "the door threshold still needs a real walk to the selected interior");
        assertTrue(core.navigation.submissions.getFirst().arrival().horizontalRadius() < 0.5D,
            "the threshold cannot satisfy the native arrival tolerance");
        coordinator.tick(2, VillagerResidentViews.capture(2, resident), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size(), "one in-flight trip retains ownership");
        assertTrue(core.control.bedRequests.isEmpty());
        assertTrue(arrivals.isEmpty(), "an admitted approach is not an arrival");

        core.navigation.arrive(core.navigation.requestsFor(resident.actorId()).getLast());
        resident.position().setZ(inside.getZ());
        coordinator.tick(3, VillagerResidentViews.capture(3, resident), Set.of(), Set.of());
        coordinator.tick(4, VillagerResidentViews.capture(4, resident), Set.of(), Set.of());
        assertEquals(1, arrivals.size(), "the captured indoor stance is reported once");
    }

    @Test
    void guestAlreadyWaitingIndoorsCanUseARealSurfaceThatBecomesAvailableLater() {
        final var core=bedUse();
        final var world=new VillagerWorldFixture();
        final var coordinator=rhythm(core,beds(core),(kind,observedWorld,x,y,z)->null);
        final var guest=baker(world,VillagerDailyPhase.SLEEPING);
        guest.position().setX(40.5D);
        guest.position().setZ(40.5D);
        final boolean[] available={false};
        coordinator.guests(view->List.of(new VillagerDailyRhythmCoordinator.GuestPlace(world.location(40.5,64,40.5),"host house")),Logger.getLogger("test"));
        coordinator.guestSleep(new VillagerDailyRhythmCoordinator.GuestSleep() {
            @Override public java.util.Optional<ai.epic.core.api.WorldPosition> bed(final VillagerResidentView view,final VillagerDailyRhythmCoordinator.GuestPlace place) {
                return available[0] ? java.util.Optional.of(VillagerCoreApiFixture.position(40,64,40)) : java.util.Optional.empty();
            }
            @Override public boolean claim(final ai.epic.core.api.actor.ActorId actor,final ai.epic.core.api.WorldPosition at) { return available[0]; }
            @Override public void retain(final Set<ai.epic.core.api.actor.ActorId> held) { }
        });
        coordinator.tick(1,VillagerResidentViews.capture(1,guest),Set.of(),Set.of());
        assertTrue(core.control.bedRequests.isEmpty());
        assertTrue(core.navigation.submissions.isEmpty());
        assertTrue(coordinator.nightReport(guest.actorId(), 1).contains("guest_stance=40,64,40 home_trip=none"));
        available[0]=true;
        coordinator.tick(2,VillagerResidentViews.capture(2,guest),Set.of(),Set.of());
        coordinator.tick(3,VillagerResidentViews.capture(3,guest),Set.of(),Set.of());
        assertEquals(1,core.control.bedRequests.size());
        assertEquals(40,core.control.bedRequests.getFirst().bed().orElseThrow().x());
    }

    private static VillagerBedEntries beds(final VillagerCoreApiFixture core) {
        return new VillagerBedEntries(core.control, core.capabilities, core.state, Logger.getLogger("test"));
    }

    private static VillagerCoreApiFixture bedUse() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.capabilities.enable(ActorCapability.BED_USE);
        core.control.bedUseSupported = true;
        return core;
    }

    private static VillagerDailyRhythmCoordinator rhythm(
        final VillagerCoreApiFixture core,
        final VillagerBedEntries beds,
        final VillagerVillageFeatureCatalog.StandpointResolver resolver
    ) {
        return new VillagerDailyRhythmCoordinator(core.navigation, core.outcomes(), beds, resolver);
    }

    private static VillagerResidentView baker(final VillagerWorldFixture world, final VillagerDailyPhase phase) {
        return VillagerResidentViews.view(world, 4, "baker", VillagerScheduleKind.STANDARD, phase, false);
    }

    private static VillagerResidentCapture capture(
        final long tick,
        final VillagerResidentView view,
        final VillagerDailyPhase phase
    ) {
        return VillagerResidentViews.capture(tick, VillagerResidentViews.withPhase(view, phase, false));
    }
}
