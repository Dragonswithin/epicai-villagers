package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.ControlStatus;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.control.HorseTamingSnapshot;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWishKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerHorseSaddling}: a farmer of a village with an unsaddled horse its body tamed wants a saddle; one
 * carrying a saddle holds it and asks Core for one use on that horse; only the horse's real saddle slot ends the job;
 * a wild, foreign-owned, ridden or camel mount, an already saddled horse, a busy or alarmed farmer and disabled
 * livestock work start nothing; a farmer taken by another owner has its request cancelled.
 */
final class VillagerHorseSaddlingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer =
        VillagerResidentViews.view(this.world, 1, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final UUID body = UUID.fromString(this.farmer.snapshot().providerKey().value());
    private final UUID horse = UUID.randomUUID();
    private final List<UUID> targets = new ArrayList<>(List.of(this.horse));
    private final Map<UUID, Boolean> saddled = new HashMap<>();
    private final List<UUID> released = new ArrayList<>();

    private void horse(final String kind, final boolean tamed, final Optional<UUID> owner, final List<UUID> riders) {
        this.core.control.horses.put(this.horse, new HorseTamingSnapshot(this.horse, VillagerCoreApiFixture.position(8.5, 64, .5), kind,
            true, tamed, owner, 0, 100, riders, 1));
    }

    private boolean penned = true;

    private VillagerHorseSaddling saddling() {
        final VillagerHorseSaddling saddling = new VillagerHorseSaddling(this.core.control, this.core.inventory, view -> List.copyOf(this.targets),
            id -> Optional.ofNullable(this.saddled.get(id)), actor -> this.released.add(actor.value()), Logger.getLogger("test"));
        // A closed horse pen whose inside holds the horse at 8.5, 64, 0.5.
        saddling.pens(view -> this.penned ? List.of(new VillagerAnimalPenStore.Plan(UUID.randomUUID(), view.villageKey(), this.world.worldId(),
            VillagerHorseSaddling.HORSE, new VillagerAnimalPenLayout.Site(5, 64, -3), "minecraft:oak_fence", "minecraft:oak_fence_gate", true,
            Optional.empty())) : List.of());
        return saddling;
    }

    @Test
    void aHorseOutsideTheVillagesHorsePenIsNotSaddled() {
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, false);
        this.penned = false;
        final VillagerHorseSaddling saddling = saddling();
        tick(saddling, 1);
        assertTrue(saddling.wishes(this.farmer.actorId()).isEmpty(), "live 2026-11-22: the horse wandered off; a pen first");
    }

    private void tick(final VillagerHorseSaddling saddling, final long tick) {
        saddling.tick(tick, VillagerResidentViews.capture(tick, this.farmer), true, Set.of(), Set.of(), true);
    }

    @Test
    void aFarmerWithoutASaddleWantsOneAndWithOneSaddlesTheVillageHorseUntilItsSlotIsFull() {
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, false);
        final VillagerHorseSaddling saddling = saddling();
        tick(saddling, 1);
        assertEquals(1, saddling.wishes(this.farmer.actorId()).size());
        assertEquals(VillagerWishKind.WANT, saddling.wishes(this.farmer.actorId()).getFirst().kind());
        assertEquals(List.of(VillagerHorseSaddling.SADDLE), saddling.wishes(this.farmer.actorId()).getFirst().accepted());
        assertTrue(this.core.control.interactions.isEmpty(), "no saddle carried, nothing asked of Core");

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 1);
        tick(saddling, 1 + VillagerHorseSaddling.CHECK_TICKS);
        assertTrue(saddling.wishes(this.farmer.actorId()).isEmpty(), "a farmer that holds a saddle wants none");
        assertEquals(1, this.core.control.interactions.size());
        assertEquals(EntityAction.USE_HELD_ITEM, this.core.control.interactions.getFirst().action());
        assertEquals(Optional.of(this.horse), this.core.control.interactions.getFirst().target());
        assertEquals(VillagerHorseSaddling.SADDLE, this.core.inventory.held.get(this.farmer.actorId()));
        assertEquals(Set.of(this.farmer.actorId()), saddling.activeActorIds());
        assertEquals(List.of(this.farmer.actorId().value()), this.released);

        final var id = this.core.control.lastInteractionId();
        assertEquals(Optional.of(id), saddling.requestFor(this.farmer.actorId(), this.horse));
        assertTrue(saddling.requestFor(this.farmer.actorId(), UUID.randomUUID()).isEmpty());
        this.core.control.interactionStatuses.put(id, new ControlStatus(id, this.farmer.actorId(), ControlState.COMPLETED, "saddled", Instant.EPOCH));
        this.saddled.put(this.horse, true);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 0);
        tick(saddling, 2 + VillagerHorseSaddling.CHECK_TICKS);
        assertTrue(saddling.activeActorIds().isEmpty());
        tick(saddling, 2 + 10 * VillagerHorseSaddling.CHECK_TICKS);
        assertTrue(saddling.wishes(this.farmer.actorId()).isEmpty(), "a saddled horse needs nothing");
        assertEquals(1, this.core.control.interactions.size());
    }

    @Test
    void aRefusedOrLostSaddlingLeavesTheHorseToBeReadAgainAndNeverCountsAsDone() {
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, false);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 1);
        final VillagerHorseSaddling saddling = saddling();
        tick(saddling, 1);
        final var id = this.core.control.lastInteractionId();
        this.core.control.interactionStatuses.put(id, new ControlStatus(id, this.farmer.actorId(), ControlState.FAILED, "target_not_reachable", Instant.EPOCH));
        tick(saddling, 2);
        assertTrue(saddling.activeActorIds().isEmpty());
        tick(saddling, 2 + VillagerHorseSaddling.CHECK_TICKS);
        assertEquals(1, this.core.control.interactions.size(), "the horse rests before it is tried again");
        tick(saddling, 2 + VillagerHorseSaddling.REST_TICKS + VillagerHorseSaddling.CHECK_TICKS);
        assertEquals(2, this.core.control.interactions.size(), "still unsaddled, so it is tried again");
    }

    @Test
    void onlyAnUnsaddledAdultTamedVillageHorseIsSaddledByAFreeFarmer() {
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 1);
        this.saddled.put(this.horse, false);
        long tick = 1;
        horse(VillagerHorseSaddling.HORSE, false, Optional.empty(), List.of());
        tick(saddling(), tick);
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(UUID.randomUUID()), List.of());
        tick(saddling(), tick);
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of(this.body));
        tick(saddling(), tick);
        horse("minecraft:camel", true, Optional.of(this.body), List.of());
        tick(saddling(), tick);
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, true);
        tick(saddling(), tick);
        this.saddled.remove(this.horse);
        tick(saddling(), tick);
        this.saddled.put(this.horse, false);
        final VillagerHorseSaddling busy = saddling();
        busy.tick(tick, VillagerResidentViews.capture(tick, this.farmer), true, Set.of(this.farmer.actorId()), Set.of(), true);
        saddling().tick(tick, VillagerResidentViews.capture(tick, this.farmer), true, Set.of(), Set.of(this.farmer.villageKey()), true);
        saddling().tick(tick, VillagerResidentViews.capture(tick, this.farmer), false, Set.of(), Set.of(), true);
        saddling().tick(tick, VillagerResidentViews.capture(tick,
            VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.SLEEPING, false)), true, Set.of(), Set.of(), true);
        assertTrue(this.core.control.interactions.isEmpty());
        tick(saddling(), tick);
        assertEquals(1, this.core.control.interactions.size(), "the one case that qualifies");
    }

    @Test
    void aBusyFarmerStillWantsTheSaddleButPutsItOnOnlyWhenFree() {
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, false);
        final VillagerHorseSaddling saddling = saddling();
        saddling.tick(1, VillagerResidentViews.capture(1, this.farmer), true, Set.of(this.farmer.actorId()), Set.of(), true);
        assertEquals(1, saddling.wishes(this.farmer.actorId()).size(), "live 2026-11-22: Joel dug for a plot all day and never wished");
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 1);
        saddling.tick(1 + VillagerHorseSaddling.CHECK_TICKS, VillagerResidentViews.capture(101, this.farmer), true, Set.of(this.farmer.actorId()), Set.of(), true);
        assertTrue(this.core.control.interactions.isEmpty(), "busy, it does not go");
        saddling.tick(1 + 2 * VillagerHorseSaddling.CHECK_TICKS, VillagerResidentViews.capture(201, this.farmer), true, Set.of(), Set.of(), true);
        assertEquals(1, this.core.control.interactions.size());
    }

    @Test
    void aFarmerAnotherOwnerTakesHasItsSaddlingCancelled() {
        horse(VillagerHorseSaddling.HORSE, true, Optional.of(this.body), List.of());
        this.saddled.put(this.horse, false);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:saddle", 1);
        final VillagerHorseSaddling saddling = saddling();
        tick(saddling, 1);
        assertTrue(saddling.preempt(this.farmer.actorId()));
        assertEquals(1, this.core.control.cancelledInteractions.size());
        saddling.tick(2, VillagerResidentViews.capture(2, this.farmer), true, Set.of(this.farmer.actorId()), Set.of(), true);
        assertEquals(2, this.core.control.cancelledInteractions.size(), "a busy farmer's request is cancelled too");
    }
}
