package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerPlantGathering}: a hungry farmer picks the ripe bush nearest it with
 * its empty hand through Core's approach, a guard never picks, an unripe bush is left, and a fed
 * resident picks nothing; a crop farmer short of seed breaks the nearest grass, and one with the
 * seed it needs leaves it; a hungry village with no ripe bush near picks one farther out; a village's stand-in farmer breaks grass too and wishes for seed; an alarm cancels the gathering under way; and a gatherer Core refuses with
 * {@code actor_navigation_active} stays claimed and tries the same plant at the next check, unless
 * another owner holds it by then. A preempt cancels a gathering under way or drops a claim at once
 * without skipping the plant, leaves a gathering Core already commits to finish with nothing after
 * it, and changes nothing for a resident with no gathering. A farmer short of seed for field cells its village has
 * is named to gather seed first, even while another owner drives it, and not once the field waits for none. A dead bush
 * is broken for sticks, and a cobweb cut with a sword for string, a guard off duty among those who may, only by a
 * resident the host names.
 */
final class VillagerPlantGatheringTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerPlantGathering seeds = new VillagerPlantGathering(
        this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
        VillagerPlantGathering.Plant.SEED_GRASS, plants("minecraft:short_grass"), villageKey -> List.of(),
        actorId -> { }, Instant::now, Logger.getLogger("test")
    );
    private final VillagerPlantGathering berries = new VillagerPlantGathering(
        this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
        VillagerPlantGathering.Plant.BERRIES, plants("minecraft:sweet_berry_bush"), villageKey -> List.of(),
        actorId -> { }, Instant::now, Logger.getLogger("test")
    );

    @Test
    void berryHarvestReportsOnlyActualOwnershipEvidenceForItsOriginalWorldAndSoil() {
        final List<VillagerFarmCell> soils = new java.util.ArrayList<>();
        this.berries.onPlayerPlant((village, soil) -> {
            assertEquals(this.farmer.villageKey(), village);
            soils.add(soil);
        });
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final var capture = VillagerResidentViews.capture(1L, this.farmer);
        this.berries.tick(1, capture, Set.of(), Set.of());
        assertTrue(soils.isEmpty());
        this.core.worldActions.fail("player_placed");
        this.berries.tick(2, capture, Set.of(), Set.of());
        final var soil = new VillagerFarmCell(this.world.worldId(), 14, 63, 0);
        assertEquals(List.of(soil), soils);
        final long again = 2 + VillagerMutations.PLAYER_PLACED_REST_TICKS;
        this.berries.tick(again, capture, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.berries.tick(again + 1, capture, Set.of(), Set.of());
        assertEquals(List.of(soil), soils, "picking the berries does not replace the protected bush");
    }

    @Test
    void aHungryFarmerPicksTheNearestRipeBush() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(WorldActionKind.USE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(14.5D, this.core.worldActions.last().target().x(), "the unripe bush at 12 is left");
        assertEquals(this.farmer.actorId(), this.core.worldActions.last().actorId());
        assertTrue(this.core.worldActions.last().approach());
    }

    @Test
    void aCompletedOriginalHayPickupReleasesItsGathererDuringAnAlarm() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var hay = new VillagerPlantGathering(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.HAY, plants("minecraft:hay_block"), village -> List.of(),
            actor -> {}, Instant::now, Logger.getLogger("test"));
        hay.gatherFor(view -> view.actorId().equals(this.farmer.actorId()));
        final var capture = VillagerResidentViews.capture(1L, this.farmer);
        hay.tick(1L, capture, Set.of(), Set.of());
        final var cut = this.core.worldActions.last();
        final var bale = new ai.epic.core.api.inventory.ItemKey("minecraft:hay_block");
        this.core.inventory.droppedItems.add(bale);
        this.core.worldActions.completeBreak(List.of(new ai.epic.core.api.world.WorldActionDrop(UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.farmer.snapshot()).orElseThrow(),
            cut.target().worldId(), bale, 1)));
        hay.tick(2L, capture, Set.of(), Set.of());
        final var original = hay.activeHayPickup(this.farmer.villageKey()).orElseThrow();
        this.core.inventory.committing = true;
        this.core.inventory.pickupStates.put(original, ai.epic.core.api.inventory.PickupState.COMMITTING);
        final var alarm = Set.of(this.farmer.villageKey());
        hay.tick(3L, capture, alarm, Set.of());
        assertEquals(Optional.of(original), hay.activeHayPickup(this.farmer.villageKey()));
        this.core.inventory.completePickup(1);
        this.core.inventory.pickupStates.put(original, ai.epic.core.api.inventory.PickupState.COMPLETED);
        hay.tick(4L, capture, alarm, Set.of());
        assertTrue(hay.activeHayPickup(this.farmer.villageKey()).isEmpty());
        assertFalse(hay.activeActorIds().contains(this.farmer.actorId()));
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @Test
    void onlyTheResidentNamedBreaksADeadBushForSticks() {
        // sticks for a fisher's rod "from planks and from dead bushes".
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final VillagerPlantGathering bushes = new VillagerPlantGathering(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.DEAD_BUSH, plants("minecraft:dead_bush"), villageKey -> List.of(),
            actorId -> { }, Instant::now, Logger.getLogger("test"));
        bushes.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "nobody is named");
        bushes.gatherFor(view -> view.actorId().equals(this.farmer.actorId()));
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        bushes.tick(next, VillagerResidentViews.capture(next, this.farmer), Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:dead_bush", this.core.worldActions.last().expectedBlockKey());
    }

    @Test
    @ExtendWith(VillagerTestDatabase.class)
    void aGuardOffDutyCutsACobwebWithItsSwordForString(final VillagerDatabase database) {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var actor = this.guard.actorId();
        final var identity = this.guard.resident().identityId();
        final var reserved = new ItemKey("minecraft:diamond_sword");
        final var usable = new ItemKey("minecraft:iron_sword");
        final var ledger = new VillagerObligations(new VillagerObligationStore(database),
            System::currentTimeMillis, Logger.getAnonymousLogger());
        ledger.storeReserve(id -> id.equals(identity) ? Map.of(reserved, 1) : Map.of());
        final var inventory = new VillagerObligationReads(ledger).inventory(this.core.inventory,
            id -> id.equals(actor) ? Optional.of(identity) : Optional.empty());
        final var webs = new VillagerPlantGathering(
            this.core.worldActions, inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.COBWEB, plants("minecraft:cobweb"), villageKey -> List.of(),
            actorId -> { }, Instant::now, Logger.getLogger("test"));
        webs.gatherFor(view -> true);
        final long period = VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.core.inventory.carry(actor, reserved.value(), 1);
        webs.tick(1L, VillagerResidentViews.capture(1L, this.guard), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the only sword belongs to the store");
        this.core.inventory.carry(actor, usable.value(), 1);
        this.core.inventory.carry(actor, "minecraft:wooden_sword", 1);
        this.core.inventory.unreadable.add(actor);
        webs.tick(1L + period, VillagerResidentViews.capture(1L + period, this.guard), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "unknown stock authorizes no cut");

        this.core.inventory.unreadable.remove(actor);
        final long next = 1L + 2 * period;
        webs.tick(next, VillagerResidentViews.capture(next, this.guard), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals("minecraft:cobweb", this.core.worldActions.last().expectedBlockKey());
        assertEquals(Optional.of(usable), this.core.worldActions.last().carriedItem());
        assertEquals(actor, this.core.worldActions.last().actorId());
        assertEquals(1, this.core.inventory.count(actor, reserved.value()));
        final int full = this.core.inventory.snapshotReads.getOrDefault(actor, 0);
        final int counts = this.core.inventory.aggregateReads.getOrDefault(actor, 0);
        System.out.printf("cobweb material=iron_sword reserved=1 unavailableActions=0 cuts=1 full=%d counts=%d%n", full, counts);
        assertEquals(List.of(1, 4), List.of(full, counts),
            "three eligibility reads and the fresh tool choice use quantities; selecting the tool returns its full receipt");
    }

    @Test
    void aFlowerForADyeIsPickedOutsideTheVillageAndAVineIsCutOnlyWithShears() {
        // in the question dialog: dyes from picked flowers and vines cut with shears, "Vanilla way".
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var picker = this.farmer;
        final var flowers = new VillagerPlantGathering(this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), VillagerPlantGathering.Plant.FLOWER,
            VillagerPlantGathering.outside(plants("minecraft:poppy"), 20), village -> List.of(), actor -> { }, Instant::now,
            Logger.getLogger("test"));
        flowers.gatherFor(view -> true);
        flowers.tick(1L, VillagerResidentViews.capture(1L, picker), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals("minecraft:poppy", this.core.worldActions.last().expectedBlockKey());
        assertEquals(30, (int) Math.floor(this.core.worldActions.last().target().x()), "the flowers among the houses are left");
        assertEquals(Optional.empty(), this.core.worldActions.last().carriedItem(), "picked by hand");

        this.core.worldActions.submissions.clear();
        final var vines = new VillagerPlantGathering(this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), VillagerPlantGathering.Plant.VINE, plants("minecraft:vine"), village -> List.of(),
            actor -> { }, Instant::now, Logger.getLogger("test"));
        vines.gatherFor(view -> true);
        vines.tick(1L, VillagerResidentViews.capture(1L, picker), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no shears, no vine: by hand it drops nothing");
        this.core.inventory.carry(picker.actorId(), "minecraft:shears", 1);
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        vines.tick(next, VillagerResidentViews.capture(next, picker), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals("minecraft:vine", this.core.worldActions.last().expectedBlockKey());
        assertEquals(Optional.of(new ai.epic.core.api.inventory.ItemKey("minecraft:shears")), this.core.worldActions.last().carriedItem());
    }

    @Test
    void aPenLeadShortageStartsAWebCutWithoutAnyRodDemand() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var worker = this.guard;
        this.core.inventory.carry(worker.actorId(), "minecraft:wooden_sword", 1);
        final var webs = new VillagerPlantGathering(this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), VillagerPlantGathering.Plant.COBWEB, plants("minecraft:cobweb"),
            village -> List.of(), actor -> { }, Instant::now, Logger.getLogger("test"));
        webs.gatherFor(view -> VillagerRuntimeHost.needsGatheredString(false, false, 3));
        webs.tick(1L, VillagerResidentViews.capture(1L, worker), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        webs.gatherFor(view -> VillagerRuntimeHost.needsGatheredString(false, true, 5));
        long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        webs.tick(next, VillagerResidentViews.capture(next, worker), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        webs.gatherFor(view -> VillagerRuntimeHost.needsGatheredString(false, true, 3));
        next += VillagerPlantGathering.CHECK_PERIOD_TICKS;
        webs.tick(next, VillagerResidentViews.capture(next, worker), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals("minecraft:cobweb", this.core.worldActions.last().expectedBlockKey());
        assertEquals(worker.actorId(), this.core.worldActions.last().actorId());
    }

    @Test
    void aNativeNavigationHoldLeavesTheRipeBushForTheNextFreeTurn() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final var actor = this.farmer.actorId();
        final var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        this.berries.navigating(candidate -> candidate.equals(actor) && active.get());
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.berries.activeActorIds().isEmpty());

        active.set(false);
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.berries.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(actor, this.core.worldActions.last().actorId());
        assertEquals(14.5D, this.core.worldActions.last().target().x());
    }

    @Test
    void aGathererCoreRefusesWhileItsWalkStopsStaysClaimedAndTriesTheSamePlantAgain() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, VillagerPlantGathering.NAVIGATION_ACTIVE, "walking");
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(Set.of(this.farmer.actorId()), this.berries.activeActorIds(), "no other owner drives it meanwhile");

        this.core.worldActions.refusal = null;
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.berries.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(14.5D, this.core.worldActions.last().target().x(), "the same bush, not skipped");
        assertEquals(this.farmer.actorId(), this.core.worldActions.last().actorId());
    }

    @Test
    void aRefusalForASuspendedBodyPausesAllGatheringForHalfAMinute() {
        // Live 2026-12-04 on the test server: each refusal for a suspended body was followed at once by the next plant.
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT,
            "actor_body_processing_suspended", "pressure");
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.worldActions.refusal = null;
        for (long tick = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS; tick < VillagerPlantGathering.PRESSURE_PAUSE_TICKS;
                tick += VillagerPlantGathering.CHECK_PERIOD_TICKS) {
            this.berries.tick(tick, VillagerResidentViews.capture(tick, this.guard, this.farmer), Set.of(), Set.of());
        }
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing asked while paused");
        final long after = 1L + VillagerPlantGathering.PRESSURE_PAUSE_TICKS + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.berries.tick(after, VillagerResidentViews.capture(after, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "asked again after the pause");
    }

    @Test
    void aClaimedGathererThatAnotherOwnerTookIsLeftAlone() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, VillagerPlantGathering.NAVIGATION_ACTIVE, "walking");
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        this.core.worldActions.refusal = null;
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.berries.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of(this.farmer.actorId()));
        assertEquals(1, this.core.worldActions.submissions.size(), "a meal or bed that holds it comes first");
    }

    @Test
    void aFarmerShortOfSeedForItsVillagesFieldGathersSeedFirst() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final java.util.concurrent.atomic.AtomicInteger unplanted = new java.util.concurrent.atomic.AtomicInteger();
        this.seeds.seedFor(view -> unplanted.get());
        this.seeds.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of(this.farmer.actorId()));
        assertTrue(this.seeds.seedFirst().isEmpty(), "no field cell waits for seed, so a plot may be built first");

        unplanted.set(12);
        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.seeds.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of(this.farmer.actorId()));
        assertEquals(Set.of(this.farmer.actorId()), this.seeds.seedFirst(), "named though a plot step drives it now");
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 12);
        final long later = next + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.seeds.tick(later, VillagerResidentViews.capture(later, this.guard, this.farmer), Set.of(), Set.of(this.farmer.actorId()));
        assertTrue(this.seeds.seedFirst().isEmpty());
        assertTrue(this.seeds.wishes(this.farmer.actorId()).isEmpty());

        this.core.inventory.unreadable.add(this.farmer.actorId());
        final long unreadable = later + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.seeds.tick(unreadable, VillagerResidentViews.capture(unreadable, this.guard, this.farmer),
            Set.of(), Set.of(this.farmer.actorId()));
        assertEquals(Set.of(this.farmer.actorId()), this.seeds.seedFirst());
        assertEquals(12, this.seeds.wishes(this.farmer.actorId()).getFirst().missing());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the current job still holds the farmer");
        assertTrue(this.core.inventory.snapshotReads.isEmpty(), "seed priority and seed wishes use quantities only");
        assertEquals(java.util.Map.of(this.farmer.actorId(), 5), this.core.inventory.aggregateReads);
    }

    @Test
    void aFedResidentPicksNothing() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void aFarmerWithoutSeedBreaksGrassAndOneWithSeedLeavesIt() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.seeds.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:short_grass", this.core.worldActions.last().expectedBlockKey());
        assertEquals(this.farmer.actorId(), this.core.worldActions.last().actorId());

        final VillagerPlantGathering fresh = new VillagerPlantGathering(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.SEED_GRASS, plants("minecraft:short_grass"), villageKey -> List.of(), actorId -> { }, Instant::now,
            Logger.getLogger("test"));
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", ai.epic.villagers.role.VillagerNeedsPolicy.SEEDS_NEEDED);
        final int before = this.core.worldActions.submissions.size();
        fresh.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(before, this.core.worldActions.submissions.size(), "it has the seed a farmer needs");
        assertTrue(fresh.wishes(this.farmer.actorId()).isEmpty(), "a crop farmer wishes for seed by its role");
    }

    @Test
    void theStandInFarmerOfAVillageWithNoFarmerBreaksGrassAndWishesForSeed() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final java.util.List<VillagerResidentView> village = new java.util.ArrayList<>(List.of(this.guard));
        for (int bed = 20; bed < 28; bed += 2) {
            village.add(VillagerResidentViews.view(this.world, bed, "fletcher", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));
        }
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, village.toArray(VillagerResidentView[]::new));
        final VillagerResidentView standIn = village.stream().filter(view -> VillagerFarmWorkCoordinator.standInFarmer(view, capture))
            .findFirst().orElseThrow();
        this.seeds.tick(1L, capture, Set.of(), Set.of());
        assertEquals(standIn.actorId(), this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(ai.epic.villagers.role.VillagerNeedsPolicy.SEEDS_NEEDED, this.seeds.wishes(standIn.actorId()).getFirst().missing());
        assertTrue(this.seeds.wishes(this.guard.actorId()).isEmpty());
    }

    @Test
    void anAlarmCancelsTheGatheringUnderWay() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.seeds.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(Set.of(this.farmer.actorId()), this.seeds.activeActorIds());

        this.seeds.tick(2L, VillagerResidentViews.capture(2L, this.guard, this.farmer), Set.of(this.farmer.villageKey()), Set.of());

        assertEquals(List.of(this.core.worldActions.last().requestId()), this.core.worldActions.cancelled);
        assertTrue(this.seeds.activeActorIds().isEmpty());
    }

    @Test
    void aPreemptCancelsTheGatheringAndLeavesThePlantUnskipped() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        final WorldActionRequestId request = this.core.worldActions.last().requestId();

        assertTrue(this.berries.preempt(this.farmer.actorId(), 2L));
        assertEquals(List.of(request), this.core.worldActions.cancelled);
        assertTrue(this.berries.activeActorIds().isEmpty(), "the gathering ends at once");
        assertFalse(this.berries.preempt(this.farmer.actorId(), 3L), "a second preempt finds nothing");

        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        this.berries.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(14.5D, this.core.worldActions.last().target().x(), "the same bush, not skipped");
    }

    @Test
    void aPreemptDropsAClaimedGatherer() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, VillagerPlantGathering.NAVIGATION_ACTIVE, "walking");
        this.berries.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(Set.of(this.farmer.actorId()), this.berries.activeActorIds());

        assertTrue(this.berries.preempt(this.farmer.actorId(), 2L));
        assertTrue(this.berries.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.cancelled.isEmpty(), "nothing ran in Core to cancel");
    }

    @Test
    void aGatheringCoreAlreadyCommitsFinishesBeforeItsGathererIsLetGo() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final VillagerPlantGathering committing = new VillagerPlantGathering(
            this.committing(), this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.BERRIES, plants("minecraft:sweet_berry_bush"), villageKey -> List.of(),
            actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        committing.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());

        assertTrue(committing.preempt(this.farmer.actorId(), 2L));
        assertEquals(1, this.core.worldActions.cancelled.size());
        final Set<ai.epic.core.api.actor.ActorId> held = Set.of(this.farmer.actorId());
        committing.tick(3L, VillagerResidentViews.capture(3L, this.guard, this.farmer), Set.of(), held);
        assertEquals(held, committing.activeActorIds(), "still driven until Core reports the end");

        this.core.worldActions.fail("block_changed");
        committing.tick(4L, VillagerResidentViews.capture(4L, this.guard, this.farmer), Set.of(), held);
        assertTrue(committing.activeActorIds().isEmpty());
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing more is submitted");

        final long next = 1L + VillagerPlantGathering.CHECK_PERIOD_TICKS;
        committing.tick(next, VillagerResidentViews.capture(next, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(14.5D, this.core.worldActions.last().target().x(), "the failure was no fault of the bush");
    }

    @Test
    void theDeadlineKeepsTheOriginalHayCutUntilItsReceiptArrives() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var hay = new VillagerPlantGathering(
            this.committing(), this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.HAY, plants("minecraft:hay_block"), villageKey -> List.of(),
            actorId -> {}, Instant::now, Logger.getLogger("test"));
        hay.gatherFor(view -> view.actorId().equals(this.farmer.actorId()));
        final var capture = VillagerResidentViews.capture(1L, this.farmer);
        hay.tick(1L, capture, Set.of(), Set.of());
        final var cut = this.core.worldActions.last();
        final long deadline = 1L + VillagerPlantGathering.STEP_TIMEOUT_TICKS;
        hay.tick(deadline, capture, Set.of(), Set.of());
        assertEquals(Optional.of(cut.requestId().value()), hay.activeBreak(this.farmer.villageKey()));
        assertEquals(List.of(cut.requestId()), this.core.worldActions.cancelled);
        assertEquals(1, this.core.worldActions.submissions.size());

        final var bale = new ai.epic.core.api.inventory.ItemKey("minecraft:hay_block");
        this.core.inventory.droppedItems.add(bale);
        final var original = UUID.randomUUID();
        this.core.worldActions.completeBreak(List.of(new ai.epic.core.api.world.WorldActionDrop(original,
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.farmer.snapshot()).orElseThrow(),
            cut.target().worldId(), bale, 1)));
        hay.tick(deadline + 1L, capture, Set.of(), Set.of());
        assertTrue(hay.activeBreak(this.farmer.villageKey()).isEmpty());
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(Optional.of(cut.requestId()), this.core.inventory.pickups.getLast().breakOrigin());
        assertEquals(Optional.of(original), this.core.inventory.pickups.getLast().exactItemEntity());

        final var failed = new ai.epic.core.api.inventory.PickupRequestId(hay.activeHayPickup(this.farmer.villageKey()).orElseThrow());
        this.core.inventory.pickupDiagnostics.put(failed, new ai.epic.core.api.inventory.PickupStatus(failed,
            this.farmer.actorId(), ai.epic.core.api.inventory.PickupState.FAILED, Optional.of(original), 0,
            "approach_failed_no_route nav=123 goal_column_holds_no_stance", Instant.now()));
        hay.tick(deadline + 2L, capture, Set.of(), Set.of());
        hay.tick(deadline + 21L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickups.size(), "the bale gets time to settle");
        hay.tick(deadline + 22L, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(this.core.inventory.pickups.getFirst(), this.core.inventory.pickups.getLast());
        final var retry = new ai.epic.core.api.inventory.PickupRequestId(hay.activeHayPickup(this.farmer.villageKey()).orElseThrow());
        this.core.inventory.pickupDiagnostics.put(retry, new ai.epic.core.api.inventory.PickupStatus(retry,
            this.farmer.actorId(), ai.epic.core.api.inventory.PickupState.FAILED, Optional.of(original), 0,
            "item_out_of_reach", Instant.now()));
        hay.tick(deadline + 23L, capture, Set.of(), Set.of());
        assertTrue(hay.activeHayPickup(this.farmer.villageKey()).isEmpty());
        assertEquals(2, this.core.inventory.pickups.size(), "a second failure releases the obligation");
    }

    @Test
    void anAlarmDefersTheOriginalCutBaleUntilItsGathererIsFree() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        final var hay = new VillagerPlantGathering(
            this.committing(), this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.HAY, plants("minecraft:hay_block"), villageKey -> List.of(),
            actorId -> {}, Instant::now, Logger.getLogger("test"));
        hay.gatherFor(view -> view.actorId().equals(this.farmer.actorId()));
        final var capture = VillagerResidentViews.capture(1L, this.farmer);
        final var village = this.farmer.villageKey();
        final var alarm = Set.of(village);
        hay.tick(1L, capture, Set.of(), Set.of());
        final var cut = this.core.worldActions.last();
        hay.tick(2L, capture, alarm, Set.of());
        assertEquals(Optional.of(cut.requestId().value()), hay.activeBreak(village));

        final var bale = new ai.epic.core.api.inventory.ItemKey("minecraft:hay_block");
        final var original = UUID.randomUUID();
        this.core.inventory.droppedItems.add(bale);
        this.core.worldActions.completeBreak(List.of(new ai.epic.core.api.world.WorldActionDrop(original,
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.farmer.snapshot()).orElseThrow(),
            cut.target().worldId(), bale, 1)));
        hay.tick(3L, capture, alarm, Set.of());
        assertTrue(hay.activeActorIds().isEmpty(), "the completed cut must release the gatherer for shelter");
        hay.tick(4L, capture, Set.of(), Set.of(this.farmer.actorId()));
        assertTrue(this.core.inventory.pickups.isEmpty());
        hay.tick(5L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(Optional.of(cut.requestId()), this.core.inventory.pickups.getLast().breakOrigin());
        assertEquals(Optional.of(original), this.core.inventory.pickups.getLast().exactItemEntity());
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    @Test
    void aPreemptWithoutAGatheringChangesNothing() {
        assertFalse(this.berries.preempt(this.farmer.actorId(), 1L));
        assertTrue(this.core.worldActions.cancelled.isEmpty());
        assertTrue(this.berries.activeActorIds().isEmpty());
    }

    /** The fixture's world actions, except that a cancel finds the action already committing. */
    private WorldActionService committing() {
        final var actions = this.core.worldActions;
        return new WorldActionService() {
            @Override public ai.epic.core.api.world.TreeService trees(){return actions.trees();}
            @Override
            public ApiResult<WorldActionRequestId> submit(final WorldActionRequest request) {
                return actions.submit(request);
            }

            @Override
            public ApiResult<WorldActionStatus> status(final WorldActionRequestId requestId) {
                return actions.status(requestId);
            }

            @Override
            public ApiResult<WorldActionReceipt> receipt(final WorldActionRequestId requestId) {
                return actions.receipt(requestId);
            }

            @Override
            public ApiResult<WorldActionStatus> cancel(final PluginKey submitter, final WorldActionRequestId requestId) {
                actions.cancelled.add(requestId);
                return ApiResult.success(new WorldActionStatus(
                    requestId, actions.last().actorId(), WorldActionState.COMMITTING, 1.0D, "committing", Instant.now()));
            }
        };
    }

    @Test
    void aBerryBushFarBelowTheVillagesHeightIsNeverPicked() {
        // Every walking owner checked after Georgia's drowning, 2026-11-15: berries kept no height bound.
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final VillagerPlantGathering low = new VillagerPlantGathering(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.BERRIES, new VillagerPlantGathering.Plants() {
                @Override
                public List<VillagerPlantGathering.Spot> find(final World plantWorld, final Location center, final int radius,
                                                              final Set<String> blocks) {
                    return List.of(new VillagerPlantGathering.Spot(14, 64 - VillagerPlantGathering.SEED_CLIMB_BLOCKS - 1, 0,
                        "minecraft:sweet_berry_bush"));
                }

                @Override
                public boolean ready(final World plantWorld, final VillagerPlantGathering.Spot spot) {
                    return true;
                }
            }, villageKey -> List.of(), actorId -> { }, Instant::now, Logger.getLogger("test"));
        low.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "thirteen below the village: no berry is worth the climb");
    }

    /** Three plants of one block; the one at x 12 is not ready. */
    @Test
    void aPlantOnTheLevelIsNearerThanACloserOneUpTheHill() {
        final org.bukkit.Location from = new org.bukkit.Location(null, 0.5D, 67.0D, 0.5D);
        final VillagerPlantGathering.Spot level = new VillagerPlantGathering.Spot(20, 67, 0, "minecraft:short_grass");
        final VillagerPlantGathering.Spot uphill = new VillagerPlantGathering.Spot(3, 91, 0, "minecraft:short_grass");
        assertTrue(VillagerPlantGathering.way(from, level) < VillagerPlantGathering.way(from, uphill),
            "twenty blocks across cost a body nothing; twenty-four up are twenty-four jumps");
    }

    @Test
    void aHungryVillageWithNoRipeBushNearPicksOneFartherOut() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final List<Integer> radii = new java.util.ArrayList<>();
        final VillagerPlantGathering far = new VillagerPlantGathering(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            VillagerPlantGathering.Plant.BERRIES, new VillagerPlantGathering.Plants() {
                @Override
                public List<VillagerPlantGathering.Spot> find(final World plantWorld, final Location center, final int radius,
                                                              final Set<String> blocks) {
                    radii.add(radius);
                    return radius > VillagerPlantGathering.RADIUS_BLOCKS
                        ? List.of(new VillagerPlantGathering.Spot(80, 64, 0, "minecraft:sweet_berry_bush")) : List.of();
                }

                @Override
                public boolean ready(final World plantWorld, final VillagerPlantGathering.Spot spot) {
                    return true;
                }
            }, villageKey -> List.of(), actorId -> { }, Instant::now, Logger.getLogger("test"));
        far.tick(1L, VillagerResidentViews.capture(1L, this.guard, this.farmer), Set.of(), Set.of());
        assertEquals(List.of(VillagerPlantGathering.RADIUS_BLOCKS, VillagerPlantGathering.FAR_RADIUS_BLOCKS), radii);
        assertEquals(80, (int) Math.floor(this.core.worldActions.last().target().x()));
    }

    @Test
    void ordinaryFarBerryWorkWaitsForCompleteSurveyAndRechecksResidentAndNativePlant() {
        this.core.capabilities.enable(ActorCapability.BLOCK_USE);
        final var capture = VillagerResidentViews.capture(0, this.farmer);
        final var stale = new VillagerPlantGathering.Spot(69, 64, 0, "minecraft:sweet_berry_bush");
        final var current = new VillagerPlantGathering.Spot(79, 64, 0, "minecraft:sweet_berry_bush");
        final var checked = new java.util.ArrayList<VillagerPlantGathering.Spot>();
        final var work = new VillagerPlantGathering(this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), VillagerPlantGathering.Plant.BERRIES, new VillagerPlantGathering.Plants() {
                public List<VillagerPlantGathering.Spot> find(World world, Location center, int radius, Set<String> blocks) {
                    assertEquals(VillagerPlantGathering.RADIUS_BLOCKS, radius, "no distant scan during dispatch");
                    return List.of();
                }
                public boolean ready(World world, VillagerPlantGathering.Spot value) {
                    checked.add(value);
                    return value.equals(current);
                }
            }, key -> List.of(), id -> {}, Instant::now, Logger.getLogger("test"));
        final var survey = new VillagerFarPlantSurvey((world, x, z, r, start, end, blocks, found) -> {
            if (start == 0) found.add(stale);
            if (end == VillagerFarPlantSurvey.TOTAL_COLUMNS) found.add(current);
        }, world -> true);
        work.farSurvey(survey);
        final var tasks = new java.util.TreeMap<Long,Runnable>();
        final long[] now = {0};
        for (; now[0] <= 300; now[0]++) {
            final long tick = now[0];
            if (tick % 10 == 0) {
                work.tick(tick, capture, Set.of(), tick == 200 ? Set.of(this.farmer.actorId()) : Set.of());
                survey.schedule(tick, capture, Set.of(), () -> now[0], () -> true, (delay, action) -> {
                    final long due = now[0] + delay;
                    tasks.put(due, action);
                    return () -> tasks.remove(due, action);
                });
            }
            var task = tasks.remove(tick);
            if (task != null) task.run();
            if (tick < 300) assertTrue(this.core.worldActions.submissions.isEmpty());
        }
        assertEquals(List.of(stale, current), checked);
        assertEquals(this.farmer.actorId(), this.core.worldActions.last().actorId());
        assertEquals(79, (int) Math.floor(this.core.worldActions.last().target().x()));
    }

    private static VillagerPlantGathering.Plants plants(final String block) {
        return new VillagerPlantGathering.Plants() {
            @Override
            public List<VillagerPlantGathering.Spot> find(final World plantWorld, final Location center, final int radius,
                                                          final Set<String> blocks) {
                return List.of(new VillagerPlantGathering.Spot(30, 64, 0, block), new VillagerPlantGathering.Spot(14, 64, 0, block),
                    new VillagerPlantGathering.Spot(12, 64, 3, block));
            }

            @Override
            public boolean ready(final World plantWorld, final VillagerPlantGathering.Spot spot) {
                return spot.x() != 12;
            }
        };
    }
}
