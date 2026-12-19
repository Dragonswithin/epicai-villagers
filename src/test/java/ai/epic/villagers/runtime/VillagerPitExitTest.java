package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.RouteEstimate;
import ai.epic.core.api.navigation.RouteEstimateId;
import ai.epic.core.api.navigation.RouteEstimateState;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPitExit}: a free resident standing two below the ground in its village's pit is
 * walked to the ground beside it with leave to break soil and set a block; one on the pit's top step, one outside
 * and one another owner drives are left alone.
 */
final class VillagerPitExitTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView forester = VillagerResidentViews.view(
        this.world, 10, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );

    private java.util.Optional<Integer> top = java.util.Optional.empty();
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public java.util.Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
            return VillagerPitExitTest.this.top;
        }

        @Override
        public java.util.Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
            return java.util.Optional.empty();
        }
    };

    private VillagerPitExit exit(final int surfaceY) {
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerDirtPitStore.Pit pit = new VillagerDirtPitStore.Pit(0, this.world.worldId(), x - 2, z - 2, surfaceY, 60, 0, true, VillagerDirtPitLayout.DROP);
        return new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(this.forester.villageKey(), List.of(pit)),
            this.ground, Instant::now, Logger.getLogger("test"));
    }

    @Test
    void aResidentStandingDownInItsVillagesPitIsWalkedOutWithLeaveToDig() {
        final int feet = this.forester.position().getBlockY();
        final VillagerPitExit exit = this.exit(feet + 1);
        final var farFrame = new ai.epic.core.api.world.BlockCoordinate(-119, feet - 1, -63);
        exit.ownBlocks(world -> java.util.Optional.of(Set.of(farFrame)));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of(this.forester.actorId()));
        assertTrue(this.core.navigation.requests.isEmpty(), "another owner drives it");

        exit.tick(1L + VillagerPitExit.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().stream().reduce((first, last) -> last).orElseThrow();
        assertEquals(this.forester.actorId(), request.actorId());
        assertEquals(feet + 2.0D, request.target().y(), "onto the ground beside the pit");
        assertTrue(request.constraints().allowBlockBreaking() && request.constraints().allowBlockPlacement());
        assertEquals(Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK),
            request.routeMutation().orElseThrow().authorization().allowedKinds());
        assertEquals(Set.of(farFrame), request.routeMutation().orElseThrow().exclusions().orElseThrow().cells());
        assertEquals(Set.of(this.forester.actorId()), exit.activeActorIds());
    }

    @Test
    void theGoalStandsOnTheGroundBesideThePitAndFieldWorkWaits() {
        final int feet = this.forester.position().getBlockY();
        // Live 2026-11-13, Stonewatch: the ground beside the pit lay below its rim and the goal hung over it.
        this.top = java.util.Optional.of(feet - 1);
        final VillagerPitExit exit = this.exit(feet + 1);
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of(this.forester.actorId()));
        assertEquals(Set.of(this.forester.actorId()), exit.standingActorIds(), "known to be in the pit while another owner drives it");
        exit.tick(1L + VillagerPitExit.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().stream().reduce((first, last) -> last).orElseThrow();
        assertEquals((double) feet, request.target().y(), "on the top block of that column");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"no_route_in_known_world", "target_enclosed", "world_capture_incomplete"})
    void aStalledResidentNeedsAnExactRimRefusalBeforeTheShortSoilEscape(final String detail) {
        final var at = this.forester.position();
        final int x = at.getBlockX();
        final int y = at.getBlockY();
        final int z = at.getBlockZ();
        final VillagerQuarrySites.Ground bank = new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(org.bukkit.World world, int cx, int cz) {
                return Optional.of(y - 1);
            }
            @Override public Optional<String> key(org.bukkit.World world, int cx, int cy, int cz) {
                if (cx == x - 1 && cz == z - 1 && cy <= y + 1) return Optional.of("minecraft:grass_block");
                final boolean steep = cx == x - 1 && cz == z || cx == x && cz == z + 1;
                return Optional.of(cy <= (steep ? y + 2 : y - 1) ? "minecraft:dirt" : "minecraft:air");
            }
        };
        final var exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), Map::of, bank, Instant::now,
            Logger.getLogger("test"));
        final var actor = this.forester.actorId();
        final var estimateId = new RouteEstimateId(UUID.randomUUID());
        this.core.navigation.estimateRequest = request -> {
            assertEquals(actor, request.actorId());
            assertEquals(x - 0.5D, request.target().x());
            assertEquals(y + 2.0D, request.target().y());
            assertEquals(z - 0.5D, request.target().z());
            return ApiResult.accepted(estimateId);
        };
        this.core.navigation.estimateResult = id -> {
            assertEquals(estimateId, id);
            final var state = detail.equals("world_capture_incomplete") ? RouteEstimateState.UNKNOWN : RouteEstimateState.NO_ROUTE;
            return ApiResult.success(new RouteEstimate(id, actor, state, Optional.empty(), Optional.empty(), detail, Instant.EPOCH));
        };
        exit.onEvent(new CoreEvent(1, CoreEventKind.NAVIGATION, Optional.of(actor), Optional.empty(), "navigation_failed", 1,
            Instant.EPOCH, Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.FAILED,
                Optional.of(NavigationFailureReason.PLANNING_LIMIT), Optional.of("goal_approach_stalled_best=5.0_now=8.0_ticks=1200"),
                Optional.empty(), Optional.empty())), UUID.randomUUID()));
        exit.tick(1, VillagerResidentViews.capture(1, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "the estimate itself grants no motion or mutation");
        assertEquals(Set.of(actor), exit.inHoleActorIds());

        final long later = 1 + VillagerPitExit.CHECK_PERIOD_TICKS;
        exit.tick(later, VillagerResidentViews.capture(later, this.forester), Set.of());
        if (!detail.equals("no_route_in_known_world")) {
            assertTrue(this.core.navigation.requests.isEmpty());
            assertTrue(exit.inHoleActorIds().isEmpty());
            return;
        }
        final var request = this.core.navigation.requests.values().iterator().next();
        final var permission = request.routeMutation().orElseThrow();
        assertEquals(Set.of("minecraft:dirt", "minecraft:grass_block"), permission.breakableBlocks());
        assertEquals(3, permission.maximumChangedBlocks());
        assertTrue(permission.exclusions().orElseThrow().cells().contains(
            new ai.epic.core.api.world.BlockCoordinate(x - 1, y + 1, z - 1)));
        assertFalse(permission.mayPlace());
        assertEquals(Set.of(actor), exit.activeActorIds());
    }

    @Test
    void aResidentInAHoleOfAnyMakingDigsOutTowardItsLowestRim() {
        // Live 2026-11-13: Hollowmead's blacksmith, a hundred blocks from home, every cell round her two to four above.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final java.util.Map<String, Integer> walls = new java.util.HashMap<>();
        final VillagerQuarrySites.Ground hole = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                // Her own column is open above the floor; every other column is stone up to its wall height.
                final int top = cx == x && cz == z ? feet - 1 : walls.getOrDefault(cx + "," + cz, feet + 2);
                return java.util.Optional.of(cy <= top ? "minecraft:stone" : "minecraft:air");
            }
        };
        walls.put((x + 1) + "," + z, feet + 1);
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), hole, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().stream().reduce((first, last) -> last).orElseThrow();
        assertEquals(x + 1.5D, request.target().x(), "toward the lowest rim, two above her feet on the east");
        assertEquals(feet + 2.0D, request.target().y());
        assertTrue(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:stone"), "stone by its own key");
        assertEquals(VillagerPitExit.MAXIMUM_DIG_TICKS_IN_A_HOLE, request.routeMutation().orElseThrow().maximumDigTicksPerBlock());
        assertEquals(Set.of(this.forester.actorId()), exit.standingActorIds());
        assertEquals(Set.of(this.forester.actorId()), exit.inHoleActorIds());
        assertTrue(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:oak_leaves"), "a rim of leaves is cut too");

        // While her own way out runs she counts as driven; that is not ended as another owner's work would be.
        final java.util.List<ai.epic.core.api.actor.ActorId> released = new java.util.ArrayList<>();
        exit.releaseFromAHole(released::add);
        exit.tick(1L + VillagerPitExit.CHECK_PERIOD_TICKS / 2, VillagerResidentViews.capture(2L, this.forester), Set.of(this.forester.actorId()));
        exit.tick(1L + VillagerPitExit.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.forester), Set.of(this.forester.actorId()));
        assertTrue(released.isEmpty(), "her own walk out is not cut short");
        // The try fails: she is still nobody's errand, and the exit is tried again only after its rest.
        this.core.navigation.fail(this.core.navigation.requests.keySet().iterator().next());
        exit.tick(1L + 2 * VillagerPitExit.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(3L, this.forester), Set.of(this.forester.actorId()));
        assertEquals(Set.of(this.forester.actorId()), exit.inHoleActorIds(), "a failed try does not put her back among the free");
        assertEquals(java.util.List.of(this.forester.actorId()), released, "and what another owner has begun with her meanwhile is ended");
    }

    @Test
    void aRimOnATreesLogIsNoGoal() {
        // Live 2026-11-15: Benedict, in a half-felled oak, was sent toward a log that a felling had taken, over air.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground hole = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                // The east column is a log up to one above her feet, the lowest rim; the rest stone up to two above.
                if (cx == x && cz == z) {
                    return java.util.Optional.of(cy <= feet - 1 ? "minecraft:stone" : "minecraft:air");
                }
                if (cx == x + 1 && cz == z) {
                    return java.util.Optional.of(cy <= feet + 1 ? "minecraft:oak_log" : "minecraft:air");
                }
                return java.util.Optional.of(cy <= feet + 2 ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), hole, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().stream().reduce((first, last) -> last).orElseThrow();
        assertTrue(request.target().x() != x + 1.5D || request.target().z() != z + 0.5D, "not onto the log");
        assertEquals(feet + 3.0D, request.target().y(), "onto stone, three above her feet");
    }

    @Test
    void theRimBesideADropIsNotChosen() {
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground hole = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cx == x && cz == z) {
                    return java.util.Optional.of(cy <= feet - 1 ? "minecraft:stone" : "minecraft:air");
                }
                if (cx == x - 1 && cz == z) {
                    // The west wall is two blocks of leaves hanging over open air: the lowest rim, with a drop under it.
                    return java.util.Optional.of(cy == feet || cy == feet + 1 ? "minecraft:oak_leaves" : "minecraft:air");
                }
                // Every other side is stone to three above her feet.
                return java.util.Optional.of(cy <= feet + 2 ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), hole, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().stream().reduce((first, last) -> last).orElseThrow();
        assertTrue(request.target().x() != x - 0.5D, "not toward the side with open air under its wall");
        assertEquals(feet + 3.0D, request.target().y(), "a whole wall's rim, though it is higher");
    }

    @Test
    void aResidentShutInByAHousesWallsIsNotDugOutThroughThem() {
        // Team-lead, 2026-11-15, on 634478d: with a crawl trap now the hole exit's to free, a resident shut in a house's
        // cobblestone could be dug out through the village's own walls. A built wall is no way out; natural stone still is.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final java.util.Map<String, String> sides = new java.util.HashMap<>();
        final VillagerQuarrySites.Ground house = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cy < feet) {
                    return java.util.Optional.of("minecraft:stone");
                }
                final int top = cx == x && cz == z ? feet - 1 : feet + 2;
                return java.util.Optional.of(cy <= top ? sides.getOrDefault(cx + "," + cz, "minecraft:cobblestone") : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), house, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "no stair is cut into a cobblestone wall");
        for (String built : Set.of("minecraft:cobblestone", "minecraft:sandstone", "minecraft:terracotta", "minecraft:snow_block",
            "minecraft:dirt_path")) {
            assertFalse(VillagerPitExit.BROKEN_IN_A_HOLE.contains(built), built + " is what villages are built of");
            assertFalse(VillagerPitExit.BROKEN.contains(built), built + " is no pit's either");
        }

        // One side of natural stone is still a way out, and the walk goes there.
        sides.put((x - 1) + "," + z, "minecraft:stone");
        final VillagerPitExit again = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), house, Instant::now,
            Logger.getLogger("test"));
        again.tick(1L, VillagerResidentViews.capture(2L, this.forester), Set.of());
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertEquals(x - 0.5D, request.target().x(), "toward the stone, not the cobblestone");
        assertFalse(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:cobblestone"));
    }

    @Test
    void sharedDutyPassesCheckOnlyLocalSolidsUntilAnEscapeIsActuallyIssued() {
        final int feet = this.forester.position().getBlockY();
        final var roster = new java.util.ArrayList<VillagerResidentView>();
        final int count = 10;
        for (int i = 0; i < count; i++) {
            roster.add(VillagerResidentViews.view(this.world, 8 * i, "forester", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false));
        }
        final boolean[] enclosed = {false};
        final var ground = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(org.bukkit.World world, int x, int z) {
                return java.util.Optional.of(feet + 1);
            }
            @Override
            public java.util.Optional<String> key(org.bukkit.World world, int x, int y, int z) {
                final boolean raised = Math.floorMod(x, 8) == 1 || enclosed[0] && (x != 0 || z != 0);
                return java.util.Optional.of(y <= (raised ? feet + 1 : feet - 1) ? "minecraft:dirt" : "minecraft:air");
            }
        };
        final int[] full = {0};
        final int[] local = {0};
        final var east = new ai.epic.core.api.world.BlockCoordinate(1, feet, 0);
        final var distant = new ai.epic.core.api.world.BlockCoordinate(128, feet, 4);
        final var exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), ground, Instant::now,
            Logger.getLogger("local-escape"));
        exit.ownBlocks(new VillagerOwnBlocks() {
            @Override
            public java.util.Optional<Set<ai.epic.core.api.world.BlockCoordinate>> cells(java.util.UUID world) {
                full[0]++;
                return java.util.Optional.of(Set.of(east, distant));
            }
            public java.util.Optional<java.util.function.Predicate<ai.epic.core.api.world.BlockCoordinate>> local(java.util.UUID world) {
                local[0]++;
                return java.util.Optional.of(east::equals);
            }
        });
        final long period = VillagerPitExit.CHECK_PERIOD_TICKS;
        for (int pass = 0; pass < 7; pass++) {
            exit.tick(1L + pass * period, new VillagerResidentCapture(roster, true, 1L + pass * period), Set.of());
        }
        assertTrue(this.core.navigation.requests.isEmpty(), "a normal step remains open after each first solid side");
        assertEquals(List.of(70, 0), List.of(local[0], full[0]), "seven real due passes for ten active residents");
        enclosed[0] = true;
        exit.tick(1L + 7 * period, new VillagerResidentCapture(List.of(roster.getFirst()), true, 1L + 7 * period), Set.of());
        final var request = this.core.navigation.requests.values().iterator().next();
        assertEquals(Set.of(east, distant), request.routeMutation().orElseThrow().exclusions().orElseThrow().cells());
        assertEquals(1, full[0], "the actual submitted route still binds the complete fresh original set");
    }

    @Test
    void anUnownedDirtRimCanBeUsedWhileExactBarricadesAndFramesStayProtected() {
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground hole = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet + 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                final int top = cx == x && cz == z ? feet - 1 : feet + 1;
                return java.util.Optional.of(cy <= top ? "minecraft:dirt" : "minecraft:air");
            }
        };
        final var logger = Logger.getLogger("own-blocks-hole");
        final var exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), hole, Instant::now, logger);
        final var protectedDirt = new ai.epic.core.api.world.BlockCoordinate(x + 1, feet, z);
        final var frame = new ai.epic.core.api.world.BlockCoordinate(x - 12, feet, z);
        exit.ownBlocks(world -> java.util.Optional.of(Set.of(protectedDirt, frame)));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        final NavigationRequest escape = this.core.navigation.requests.values().iterator().next();
        assertFalse((int) Math.floor(escape.target().x()) == x + 1 && (int) Math.floor(escape.target().z()) == z,
            "a different natural dirt rim remains reachable");
        final var grant = escape.routeMutation().orElseThrow();
        assertTrue(grant.breakableBlocks().contains("minecraft:dirt"));
        assertFalse(grant.releaseAllowed());
        assertEquals(this.world.worldId(), grant.exclusions().orElseThrow().worldId());
        assertEquals(Set.of(protectedDirt, frame), grant.exclusions().orElseThrow().cells());
    }

    @Test
    void unreadableVillageOwnershipWithholdsTheMutatingEscape() {
        // Team-lead, 2026-11-15, on villagers-review's improvement: plots sit where residents fall into ditches.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground hole = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet + 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cx == x - 3 && cy == feet + 2 && cz == z) {
                    return java.util.Optional.of("minecraft:dirt");
                }
                final int top = cx == x && cz == z ? feet - 1 : feet + 1;
                return java.util.Optional.of(cy <= top ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), hole, Instant::now,
            Logger.getLogger("test"));
        exit.ownBlocks(world -> java.util.Optional.empty());
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty());
    }

    @Test
    void aHoleWalledInSandstoneIsDugOutOnlyWhereNoBuildingCanBe() {
        // Team-lead, 2026-11-15, on fbb58eb: a resident in a desert hole walled in natural sandstone was held there for good.
        final VillagerResidentView far = new VillagerResidentView(this.forester.resident(), this.forester.snapshot(), this.forester.world(),
            this.world.location(300.5D, 64.0D, 0.5D), this.forester.phase(), this.forester.onDuty(), this.forester.villageKey(),
            this.forester.villageCenter());
        final int feet = 64;
        final VillagerQuarrySites.Ground desert = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet + 2);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cy < feet) {
                    return java.util.Optional.of("minecraft:sandstone");
                }
                final boolean own = (cx == 300 || cx == 10) && cz == 0;
                return java.util.Optional.of(!own && cy <= feet + 2 ? "minecraft:sandstone" : "minecraft:air");
            }
        };
        final VillagerWildWalls walls = new VillagerWildWalls((world, x0, y0, z0, x1, y1, z1) -> false, desert);

        // Far beyond its village's radius, no plan and no fixture near: the sandstone is dug.
        final VillagerPitExit wild = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), desert, Instant::now,
            Logger.getLogger("test"));
        wild.wildWalls(walls);
        // Its village is centred at 8 and its one home, its bed, is at 10: 300 is far beyond its radius.
        wild.tick(1L, VillagerResidentViews.capture(1L, far), Set.of());
        assertEquals(1, this.core.navigation.requests.size(), "out of the wild hole");
        final NavigationRequest request = this.core.navigation.requests.values().iterator().next();
        assertEquals(far.actorId(), request.actorId());
        assertTrue(request.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:sandstone"));

        // The same hole inside the village's radius keeps the narrow set: no stair is cut into sandstone there.
        this.core.navigation.requests.clear();
        final VillagerPitExit village = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), desert, Instant::now,
            Logger.getLogger("test"));
        village.wildWalls(walls);
        village.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "a village's sandstone is never dug through");
    }

    @Test
    void aResidentWithOneCellToStepOrJumpToIsInNoHole() {
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground ledge = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                // Walls of three all round, but one side only a block up: a jump.
                final int top = cx == x && cz == z ? feet - 1 : cx == x - 1 && cz == z ? feet : feet + 2;
                return java.util.Optional.of(cy <= top ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), ledge, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty());
        assertTrue(exit.standingActorIds().isEmpty());
    }

    @Test
    void aFarmerOnFarmlandAmongWheatIsInNoHole() {
        // Live 2026-11-14 (villagers-scout, the test server' block read): Maya stood on dry farmland among age-0 wheat at
        // Greenhollow and was read two deep in a hole, her position's block y being the farmland's own cell.
        final int inFarmland = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground field = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(inFarmland);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cy < inFarmland) {
                    return java.util.Optional.of("minecraft:dirt");
                }
                if (cy == inFarmland) {
                    return java.util.Optional.of((cx + cz) % 3 == 0 && (cx != x || cz != z) ? "minecraft:grass_block" : "minecraft:farmland");
                }
                return java.util.Optional.of(cy == inFarmland + 1 ? "minecraft:wheat" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), field, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "a crop is no wall, and her feet are above the farmland");
        assertTrue(exit.standingActorIds().isEmpty());
    }

    @Test
    void aResidentOnAPillarOrARoofIsInNoHole() {
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground pillar = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(cx == x && cz == z ? feet - 1 : feet - 10);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                // One column of stone under her feet; every cell round it is open air down to ground ten below.
                return java.util.Optional.of(cy <= (cx == x && cz == z ? feet - 1 : feet - 10) ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), pillar, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "a drop too deep to take is not a wall");
        assertTrue(exit.standingActorIds().isEmpty(), "and she is not named as standing in a hole");
    }

    @Test
    void aResidentSwimmingInALakeIsInNoHole() {
        // Live 2026-11-15: Sandwall's Eric swam thirteen blocks down a lake and was read as in a hole with no place to stand.
        final int feet = this.forester.position().getBlockY();
        final VillagerQuarrySites.Ground lake = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                return java.util.Optional.of(cy < feet ? "minecraft:sand" : cy <= feet + 12 ? "minecraft:water" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), lake, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "water round it is no wall: it swims");
        assertTrue(exit.standingActorIds().isEmpty());
        assertTrue(exit.inHoleActorIds().isEmpty());
    }

    @Test
    void aResidentStandingInATreesLeavesIsInNoHole() {
        // Live 2026-11-15, 18:43:08: Elsa, at the foot of an oak she was felling, was said to stand in a hole with no place to
        // stand within six blocks above, and in the same second the leaf escape broke the leaf at her head and she was out.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground canopy = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                // Ground below her feet, the trunk's leaves at her head and all round her from her feet up.
                if (cy < feet) {
                    return java.util.Optional.of("minecraft:grass_block");
                }
                if (cx == x && cz == z) {
                    return java.util.Optional.of(cy == feet ? "minecraft:air" : "minecraft:oak_leaves");
                }
                return java.util.Optional.of("minecraft:oak_leaves");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), canopy, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "leaves round its head are the leaf escape's, not a hole's");
        assertTrue(exit.inHoleActorIds().isEmpty());

        // villagers-review on c48c61e: a leaf a player placed the leaf escape leaves standing, so it is a wall like any.
        exit.leafLeftFor(actorId -> actorId.equals(this.forester.actorId()));
        exit.tick(1L + VillagerPitExit.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(1L + VillagerPitExit.CHECK_PERIOD_TICKS,
            this.forester), Set.of());
        assertTrue(exit.inHoleActorIds().contains(this.forester.actorId()), "shut in by a player's leaf, it is in a hole");
    }

    @Test
    void aResidentBoxedInByAFallenCanopyWalksOutThroughTheLeavesAtItsOwnLevel() {
        // Live 2026-11-15, 20:06: Elsa, under the canopy of the oak she had felled, with leaves beside her feet and head on
        // every side and every rim on leaves, was said to have no place to stand within six blocks and waited.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground canopy = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cy < feet) {
                    return java.util.Optional.of("minecraft:grass_block");
                }
                if (cx == x && cz == z) {
                    return java.util.Optional.of("minecraft:air");
                }
                return java.util.Optional.of("minecraft:oak_leaves");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), canopy, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertEquals(1, this.core.navigation.requests.size(), "out through the leaves beside it");
        final ai.epic.core.api.navigation.NavigationRequest out = this.core.navigation.requests.values().iterator().next();
        assertEquals(feet, (int) Math.floor(out.target().y()), "at its own level");
        assertTrue(out.routeMutation().orElseThrow().breakableBlocks().contains("minecraft:oak_leaves"));
    }

    @Test
    void aResidentUnderLeavesAtHeadHeightWalksOutThroughThem() {
        // Live 2026-11-15, the desert village: Leon at -830,74,602, open ground at his feet on every side, leaves at his
        // head on three sides and the log on the fourth.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground pocket = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cy < feet) {
                    return java.util.Optional.of("minecraft:grass_block");
                }
                if (cx == x + 1 && cz == z) {
                    return java.util.Optional.of("minecraft:jungle_log");
                }
                if (cy == feet || cx == x && cz == z && cy == feet + 1) {
                    return java.util.Optional.of(cx == x && cz == z ? "minecraft:vine" : "minecraft:short_grass");
                }
                return java.util.Optional.of("minecraft:jungle_leaves");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), pocket, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertEquals(1, this.core.navigation.requests.size(), "out through the leaves beside its head");
        assertEquals(feet, (int) Math.floor(this.core.navigation.requests.values().iterator().next().target().y()));
    }

    @Test
    void aPuddleOnAHolesFloorLeavesItAHole() {
        // villagers-review on 79c0c9a: one block of water on the floor of a shaft does not reach its rim.
        final int feet = this.forester.position().getBlockY();
        final int x = this.forester.position().getBlockX();
        final int z = this.forester.position().getBlockZ();
        final VillagerQuarrySites.Ground puddle = new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World world, final int cx, final int cz) {
                return java.util.Optional.of(feet - 1);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World world, final int cx, final int cy, final int cz) {
                if (cx == x && cz == z) {
                    return java.util.Optional.of(cy < feet ? "minecraft:stone" : cy == feet ? "minecraft:water" : "minecraft:air");
                }
                return java.util.Optional.of(cy <= feet + 2 ? "minecraft:stone" : "minecraft:air");
            }
        };
        final VillagerPitExit exit = new VillagerPitExit(this.core.navigation, this.core.outcomes(), () -> Map.of(), puddle, Instant::now,
            Logger.getLogger("test"));
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertEquals(Set.of(this.forester.actorId()), exit.inHoleActorIds(), "walls three high round a puddle: a hole still");
        assertTrue(!this.core.navigation.requests.isEmpty(), "and it digs out");
    }

    @Test
    void aResidentOnThePitsTopStepIsLeftAlone() {
        final VillagerPitExit exit = this.exit(this.forester.position().getBlockY());
        exit.tick(1L, VillagerResidentViews.capture(1L, this.forester), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "one block below the ground is a step it walks up");
    }
}
