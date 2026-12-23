package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerMealBreaks}: a hungry on-duty guard takes a meal break until it
 * is fed or the break times out, with no supply from Villagers, and fighting, held, off-duty, and
 * unreadable guards take no break; a hungry awake worker takes one only while it carries food,
 * or once it starves without any, so the storehouse may serve it; each change of a resident's hunger, starving,
 * at the edge and fed, is told once; and a food bar Core cannot read is not taken for an empty one.
 */
final class VillagerMealBreaksTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
    );
    private final VillagerResidentView sleeper = VillagerResidentViews.view(
        this.world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false
    );
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.guard, this.sleeper);

    @BeforeEach
    void registerGuards() {
        this.core.actors.snapshots.put(this.guard.actorId(), this.guard.snapshot());
        this.core.actors.snapshots.put(this.sleeper.actorId(), this.sleeper.snapshot());
    }

    @Test
    void hungryGuardEatsUntilFedWithNothingSupplied() {
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(this.guard.actorId(), 15);
        this.core.state.food.put(this.sleeper.actorId(), 3);

        final VillagerMealBreaks.UpkeepSummary first = upkeep.tick(1L, this.capture, Map.of(), Set.of());
        assertEquals(List.of(this.guard.actorId()), first.mealsStarted());
        assertTrue(this.core.mannequins.loadouts.isEmpty());
        assertEquals(Set.of(this.guard.actorId()), upkeep.eatingActorIds());

        final VillagerMealBreaks.UpkeepSummary eating = upkeep.tick(
            11L, this.capture, Map.of(this.guard.actorId(), List.of(episode(ReflexEpisodeKind.FOOD_RECOVERY))), Set.of()
        );
        assertTrue(eating.mealsStarted().isEmpty());
        assertEquals(1, eating.eating());

        this.core.state.food.put(this.guard.actorId(), VillagerMealBreaks.MEAL_FOOD_LEVEL);
        upkeep.tick(21L, this.capture, Map.of(), Set.of());
        assertEquals(Set.of(), upkeep.eatingActorIds());
    }

    @Test
    void aFoodBarIsReadOrSaidToBeUnknown() {
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(this.guard.actorId(), 0);
        assertEquals(OptionalInt.of(0), upkeep.foodLevel(this.guard.actorId()));
        this.core.state.hungerUnreadable.add(this.guard.actorId());
        assertEquals(OptionalInt.empty(), upkeep.foodLevel(this.guard.actorId()));
        assertTrue(upkeep.eatingActorIds().isEmpty(), "looking starts no meal");
    }

    @Test
    void aHungryWorkerTakesABreakOnlyWhileItCarriesFood() {
        final VillagerResidentView forester = VillagerResidentViews.view(
            this.world, 14, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture workers = VillagerResidentViews.capture(1L, forester);
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(forester.actorId(), 16);

        assertTrue(upkeep.tick(1L, workers, Map.of(), Set.of()).mealsStarted().isEmpty(), "nothing to eat, no break");

        this.core.inventory.carry(forester.actorId(), "minecraft:sweet_berries", 3);
        assertEquals(List.of(forester.actorId()),
            upkeep.tick(1L + VillagerMealBreaks.CHECK_PERIOD_TICKS, workers, Map.of(), Set.of()).mealsStarted());
        assertTrue(this.core.inventory.aggregateReads.containsKey(forester.actorId()));
        assertTrue(this.core.inventory.snapshotReads.isEmpty());
    }

    @Test
    void aStarvingWorkerWithNoFoodStopsSoTheStorehouseCanServeIt() {
        final VillagerResidentView builder = VillagerResidentViews.view(
            this.world, 14, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture workers = VillagerResidentViews.capture(1L, builder);
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(builder.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL);

        assertEquals(List.of(builder.actorId()), upkeep.tick(1L, workers, Map.of(), Set.of()).mealsStarted());
        assertTrue(upkeep.notEating(Set.of(builder.actorId())).isEmpty(), "the storehouse may serve it");
        assertEquals(Set.of(builder.actorId()), upkeep.starvingActorIds());
        assertTrue(upkeep.allowingFoodWork(Set.of(builder.actorId())).isEmpty(), "work that gets food may have it");

        final long later = 1L + VillagerMealBreaks.FETCH_TIMEOUT_TICKS;
        assertTrue(upkeep.tick(later, workers, Map.of(), Set.of()).mealsStarted().isEmpty());
        assertEquals(Set.of(builder.actorId()), upkeep.eatingActorIds(), "still starving, so its break goes on with no work in between");
        this.core.state.food.put(builder.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL + 2);
        upkeep.tick(later + 1L, workers, Map.of(), Set.of());
        assertTrue(upkeep.starvingActorIds().isEmpty(), "it has eaten");
    }

    @Test
    void aStarvingWorkerAtTheEdgeGetsNoFoodWorkUntilItHasEaten() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture workers = VillagerResidentViews.capture(1L, farmer);
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        final List<String> told = new java.util.ArrayList<>();
        upkeep.onHunger((resident, kind) -> told.add(resident.identityName() + ":" + kind));
        this.core.state.food.put(farmer.actorId(), VillagerMealBreaks.EDGE_FOOD_LEVEL + 1);
        upkeep.tick(1L, workers, Map.of(), Set.of());
        assertTrue(upkeep.edgeActorIds().isEmpty(), "above the edge food work goes on");
        assertTrue(upkeep.allowingFoodWork(Set.of(farmer.actorId())).isEmpty());

        this.core.state.food.put(farmer.actorId(), VillagerMealBreaks.EDGE_FOOD_LEVEL);
        upkeep.tick(2L, workers, Map.of(), Set.of());
        assertEquals(Set.of(farmer.actorId()), upkeep.edgeActorIds());
        assertEquals(Set.of(farmer.actorId()), upkeep.allowingFoodWork(Set.of(farmer.actorId())), "no work at all, food work included");
        assertTrue(upkeep.notEating(Set.of(farmer.actorId())).isEmpty(), "but the storehouse and its neighbours may serve it");

        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", 2);
        upkeep.tick(3L, workers, Map.of(), Set.of());
        assertTrue(upkeep.starvingActorIds().isEmpty(), "it carries food now");
        assertEquals(Set.of(farmer.actorId()), upkeep.eatingActorIds(), "and eats before it works");
        assertEquals(Set.of(farmer.actorId()), upkeep.edgeActorIds(), "the edge holds until its bar says it has eaten");
        // Live 2026-11-13: Reed's break ended at food 2 and he went back to work.
        this.core.state.food.put(farmer.actorId(), 2);
        upkeep.tick(3L + VillagerMealBreaks.FETCH_TIMEOUT_TICKS, workers, Map.of(), Set.of());
        assertEquals(Set.of(farmer.actorId()), upkeep.allowingFoodWork(Set.of(farmer.actorId())), "still no work");

        this.core.state.food.put(farmer.actorId(), VillagerMealBreaks.MEAL_FOOD_LEVEL);
        upkeep.tick(4L + VillagerMealBreaks.FETCH_TIMEOUT_TICKS, workers, Map.of(), Set.of());
        assertTrue(upkeep.edgeActorIds().isEmpty(), "fed, it works again");
        final String name = farmer.resident().identityName();
        assertEquals(List.of(name + ":STARVING", name + ":AT_THE_EDGE", name + ":FED"), told,
            "each change of its hunger told once (Villagers API 3.1 resident events)");
    }

    @Test
    void asleepOrUnreadAFarmerAtTheEdgeIsStillAtIt() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(farmer.actorId(), 2);
        upkeep.tick(1L, VillagerResidentViews.capture(1L, farmer), Map.of(), Set.of());
        assertEquals(Set.of(farmer.actorId()), upkeep.atTheEdgeActorIds());

        // Not read is not fed (live 2026-11-13: bodies not read counted as starving no more).
        this.core.state.hungerUnreadable.add(farmer.actorId());
        upkeep.tick(1L + VillagerMealBreaks.FETCH_TIMEOUT_TICKS, VillagerResidentViews.capture(2L, farmer), Map.of(), Set.of());
        assertEquals(Set.of(farmer.actorId()), upkeep.starvingActorIds(), "it starved when last read");
        assertEquals(Set.of(farmer.actorId()), upkeep.atTheEdgeActorIds());
        this.core.state.hungerUnreadable.clear();

        // Gone to bed, it is held from nothing, but it has not eaten (live 2026-11-13: two stand-ins released at nightfall).
        final VillagerResidentView asleep = VillagerResidentViews.withPhase(farmer, VillagerDailyPhase.SLEEPING, false);
        upkeep.tick(2L + VillagerMealBreaks.FETCH_TIMEOUT_TICKS, VillagerResidentViews.capture(3L, asleep), Map.of(), Set.of());
        assertTrue(upkeep.edgeActorIds().isEmpty(), "nobody drives a sleeper");
        assertEquals(Set.of(farmer.actorId()), upkeep.atTheEdgeActorIds(), "but it is at the edge still");
    }

    @Test
    void mealBreakEndsAtTheTimeoutAndTheNextCheckWaitsAFullPeriod() {
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(this.guard.actorId(), 10);
        upkeep.tick(1L, this.capture, Map.of(), Set.of());

        final long timeout = 1L + VillagerMealBreaks.MEAL_TIMEOUT_TICKS;
        assertTrue(upkeep.tick(timeout, this.capture, Map.of(), Set.of()).mealsStarted().isEmpty());
        assertEquals(Set.of(), upkeep.eatingActorIds());
        assertTrue(upkeep.tick(timeout + 10L, this.capture, Map.of(), Set.of()).mealsStarted().isEmpty());

        final VillagerMealBreaks.UpkeepSummary again = upkeep.tick(
            timeout + VillagerMealBreaks.CHECK_PERIOD_TICKS, this.capture, Map.of(), Set.of()
        );
        assertEquals(List.of(this.guard.actorId()), again.mealsStarted());
    }

    @Test
    void fightingHeldAndUnreadableGuardsTakeNoBreak() {
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(this.guard.actorId(), 5);
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fighting =
            Map.of(this.guard.actorId(), List.of(episode(ReflexEpisodeKind.GUARD_ENGAGEMENT)));

        final VillagerMealBreaks.UpkeepSummary inFight = upkeep.tick(1L, this.capture, fighting, Set.of());
        assertTrue(inFight.mealsStarted().isEmpty());
        final VillagerMealBreaks.UpkeepSummary held =
            upkeep.tick(11L, this.capture, Map.of(), Set.of(this.guard.actorId()));
        assertTrue(held.mealsStarted().isEmpty());

        this.core.state.hungerUnreadable.add(this.guard.actorId());
        assertTrue(upkeep.tick(21L, this.capture, Map.of(), Set.of()).mealsStarted().isEmpty());
        assertEquals(Set.of(), upkeep.eatingActorIds());
    }

    private static VillagerReflexEpisodes.Episode episode(final ReflexEpisodeKind kind) {
        return new VillagerReflexEpisodes.Episode(kind, Optional.empty(), 1L);
    }
}
