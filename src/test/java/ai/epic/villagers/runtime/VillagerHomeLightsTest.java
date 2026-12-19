package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHomeLights}: a resident of a dark home with no torch needs one; one
 * that carries a torch and stands inside takes it in hand and stands it on the floor in the dark
 * cell a mob could spawn in nearest its bed, against the block below; a lit home needs nothing; and
 * an asleep resident places nothing.
 */
final class VillagerHomeLightsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>(Map.of("4,64,0", "minecraft:red_bed"));
    private int light;
    private long surveyTick;
    private final Map<Long,Integer> cellReads = new java.util.TreeMap<>();

    @Test
    void aResidentOfADarkHomeNeedsATorchAndStandsItBesideItsBed() {
        final VillagerHomeLights lights = this.lights();
        lights.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of());
        assertEquals(VillagerWishPurpose.LIGHT, lights.wishes(this.baker.actorId()).getFirst().purpose());
        assertEquals(VillagerWishKind.NEED, lights.wishes(this.baker.actorId()).getFirst().kind());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.core.inventory.carry(this.baker.actorId(), "minecraft:torch", 2);
        lights.tick(1L + VillagerHomeLights.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.baker), Set.of());
        assertTrue(lights.wishes(this.baker.actorId()).isEmpty(), "it carries one");
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(3.5D, 64.0D, 0.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()), "the empty cell nearest the bed");
        assertEquals(Optional.of(BlockSide.DOWN), this.core.worldActions.last().placedAgainst());
        assertEquals("minecraft:torch", this.core.inventory.held.get(this.baker.actorId()).value());
        assertEquals(Set.of(this.baker.actorId()), lights.activeActorIds());
    }

    @Test
    void aLitHomeOrASleepingResidentLightsNothing() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:torch", 2);
        final VillagerHomeLights lights = this.lights();
        lights.tick(1L, VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.SLEEPING, false)), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "asleep");

        this.light = 12;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:torch", 0);
        lights.tick(1L + VillagerHomeLights.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.baker), Set.of());
        assertTrue(lights.wishes(this.baker.actorId()).isEmpty(), "a lit home needs no torch");
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void passiveHomesUseSeparateNativeTicksAndAnAwakeResidentStillNeedsCurrentDarkGround() {
        final var sleeping = VillagerResidentViews.withPhase(baker, VillagerDailyPhase.SLEEPING, false);
        final int firstSlot = Math.floorMod(sleeping.actorId().value().hashCode(), 9);
        final var other = java.util.stream.IntStream.range(20, 26).mapToObj(x -> VillagerResidentViews.view(world, x, "baker",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false))
            .filter(view -> Math.floorMod(view.actorId().value().hashCode(), 9) != firstSlot).findFirst().orElseThrow();
        final var second = new VillagerResidentView(other.resident(), other.snapshot(), world.world(), other.position(),
            other.phase(), false, "village-b", world.location(22.5, 64, 2.5));
        final var capture = VillagerResidentViews.capture(1L, sleeping, second);
        final var houses = List.of(VillagerGatherBuildingsTest.building(0, 1, 12, 2, true, true),
            VillagerGatherBuildingsTest.building(20, 1, 12, 2, true, true));
        final var buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        buildings.tick(1, capture);
        core.survey.complete(core.survey.last(), houses, 0);
        buildings.tick(2, capture);
        core.survey.complete(core.survey.last(), houses, 0);
        buildings.tick(3, capture);
        final var lights = lights(buildings);
        final Map<Long, Runnable> queued = new java.util.TreeMap<>();
        final boolean[] awake = {true};
        lights.phaseSurveys((delay, callback) -> {
            final long at = surveyTick + delay;
            queued.put(at, callback);
            return () -> queued.remove(at, callback);
        }, () -> surveyTick, world -> awake[0]);
        light = 12;
        surveyTick = 1;
        lights.tick(surveyTick, capture, Set.of());
        int originalBoth = cellReads.remove(1L);
        assertTrue(originalBoth > 100);
        surveyTick = 91;
        lights.tick(surveyTick, capture, Set.of());
        for (surveyTick = 92; surveyTick < 101; surveyTick++) {
            if (queued.containsKey(surveyTick)) queued.remove(surveyTick).run();
        }
        assertEquals(2, cellReads.size(), "the same two complete room surveys ran on different server ticks");
        assertEquals(originalBoth, cellReads.values().stream().mapToInt(Integer::intValue).sum());
        lights.tick(surveyTick, capture, Set.of());
        assertFalse(cellReads.containsKey(101L), "unchanged sleeping homes need no repeated full scan on the due tick");
        assertTrue(core.worldActions.submissions.isEmpty());
        final var firstSlots = Set.copyOf(cellReads.keySet());
        cellReads.clear();
        surveyTick = 191;
        lights.tick(surveyTick, capture, Set.of());
        for (surveyTick = 192; surveyTick < 201; surveyTick++) {
            if (queued.containsKey(surveyTick)) queued.remove(surveyTick).run();
        }
        assertTrue(firstSlots.stream().allMatch(slot -> cellReads.containsKey(slot + VillagerHomeLights.CHECK_PERIOD_TICKS)));
        // It woke up with a torch, and a dark cell appeared after the earlier lit observation.
        light = 0;
        core.inventory.carry(baker.actorId(), "minecraft:torch", 1);
        lights.tick(surveyTick, VillagerResidentViews.capture(201L, baker, second), Set.of());
        assertEquals(1, core.worldActions.submissions.size());
        assertEquals(baker.actorId(), core.worldActions.last().actorId());
        assertTrue(cellReads.containsKey(201L));

        cellReads.clear();
        surveyTick = 291;
        lights.tick(surveyTick, capture, Set.of());
        assertFalse(queued.isEmpty());
        awake[0] = false;
        for (surveyTick = 292; surveyTick < 301; surveyTick++) {
            if (queued.containsKey(surveyTick)) queued.remove(surveyTick).run();
        }
        assertTrue(cellReads.isEmpty(), "parked or resting worlds receive no read");
        awake[0] = true;
        lights.tick(surveyTick, capture, Set.of());
        assertTrue(cellReads.containsKey(301L), "a missed observation falls back at the original deadline");
        assertEquals(1, core.worldActions.submissions.size());
        surveyTick = 391;
        lights.tick(surveyTick, capture, Set.of());
        final var late = Map.copyOf(queued);
        lights.stop();
        assertTrue(queued.isEmpty());
        cellReads.clear();
        late.forEach((at, callback) -> { surveyTick = at; callback.run(); });
        assertTrue(cellReads.isEmpty(), "a callback delivered after cancellation cannot touch the rooms");
    }

    private VillagerHomeLights lights() {
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(this.core.survey, Logger.getLogger("test"));
        final SurveyedBuilding house = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker);
        buildings.tick(1L, capture);
        this.core.survey.complete(this.core.survey.last(), List.of(house), 0);
        buildings.tick(2L, capture);
        return lights(buildings);
    }

    private VillagerHomeLights lights(final VillagerGatherBuildings buildings) {
        return new VillagerHomeLights(this.core.worldActions, this.core.inventory, this.core.workOutcomes(), buildings,
            new VillagerHomeLights.Cells() {
                @Override
                public int blockLight(final World cellWorld, final int x, final int y, final int z) {
                    return VillagerHomeLightsTest.this.light;
                }

                @Override
                public String key(final World cellWorld, final int x, final int y, final int z) {
                    cellReads.merge(surveyTick, 1, Integer::sum);
                    return VillagerHomeLightsTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air");
                }

                @Override
                public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return y < 64;
                }
            }, Instant::now, Logger.getLogger("test"));
    }
}
