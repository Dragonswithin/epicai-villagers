package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGleaning}: an awake resident that sees an item its wishes accept
 * picks up the nearest one through Core, naming the item entity, its route released first, and is driven until the pickup
 * ends; an item it does not need, one still under a pickup delay, and one beside a hostile mob are
 * left, as is one in a berry bush or at the bottom of a shaft; nothing starts in an alarmed village; two residents never go for the same item; and a
 * resident picks up what a village neighbour needs; and a resident a hold takes on its way has its
 * pickup cancelled in Core and is free at once. What nobody wishes for is picked up when the
 * village stores it and is then carried to its chest. An item Core refuses as lying at no standing place is passed
 * over, not asked again every few seconds. A farmer supplies the original drop and an off-field
 * stance to the same pickup operation, including when approaching from a distance. Timed
 * discovery controls compare actual Core sight reads and fresh work decisions across host ticks.
 * A dedicated collection owner's exact item ID stays excluded until that owner releases it.
 */
final class VillagerGleaningTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 12, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final java.util.List<ai.epic.core.api.actor.ActorId> released = new java.util.ArrayList<>();
    private final VillagerWishlists lists = new VillagerWishlists(this.core.inventory, actorId -> true);
    /** Columns whose ground is water two deep, x then z; dry grass at 63 everywhere else. */
    private final Set<String> water = new java.util.HashSet<>();
    private final VillagerLevelWay shore = new VillagerLevelWay(new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
            return Optional.of(63);
        }

        @Override
        public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
            return Optional.of(VillagerGleaningTest.this.water.contains(x + "," + z) ? "minecraft:water" : "minecraft:grass_block");
        }
    });
    private final VillagerGleaning gleaning = new VillagerGleaning(
        this.core.perception, this.core.inventory, this.core.workOutcomes(), this.lists::wishes,
        this.released::add, this.shore, java.util.logging.Logger.getLogger("test")
    );

    /** Runs only the callbacks the real gleaning owner scheduled, at controlled server ticks. */
    private final class SurveyClock {
        long now = 1;
        final Map<Long, Runnable> pending = new java.util.HashMap<>();

        void install(VillagerGleaning owner) {
            owner.phaseSurveys((delay, action) -> {
                long when = now + delay;
                assertTrue(pending.put(when, action) == null);
                return () -> pending.remove(when, action);
            }, () -> now, view -> true);
        }

        void arrive(long tick) {
            now = tick;
            core.perception.sceneTick = tick;
            Runnable callback = pending.remove(tick);
            if (callback != null) callback.run();
        }
    }

    @Test
    void nativeVillagerCannotTakeActiveHarvestButCanTakeItAfterRelease() {
        final UUID original = UUID.randomUUID();
        final var reserved = new java.util.HashSet<>(Set.of(original));
        this.gleaning.reservedHarvest(reserved::contains);
        final var stack = VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class, original, org.bukkit.entity.EntityType.ITEM);
        final var other = VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class, UUID.randomUUID(), org.bukkit.entity.EntityType.ITEM);
        final var villager = VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class, UUID.randomUUID(), org.bukkit.entity.EntityType.VILLAGER);
        final var farmer = VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class, UUID.randomUUID(), org.bukkit.entity.EntityType.MANNEQUIN);
        final var player = VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class, UUID.randomUUID(), org.bukkit.entity.EntityType.PLAYER);

        assertTrue(this.tryReservedHarvest(villager, stack));
        assertFalse(this.tryReservedHarvest(villager, other));
        assertFalse(this.tryReservedHarvest(farmer, stack));
        assertFalse(this.tryReservedHarvest(player, stack));
        reserved.clear();
        assertFalse(this.tryReservedHarvest(villager, stack));
    }

    private boolean tryReservedHarvest(final org.bukkit.entity.LivingEntity collector, final org.bukkit.entity.Item item) {
        final var event = new org.bukkit.event.entity.EntityPickupItemEvent(collector, item, 0);
        this.gleaning.onReservedHarvestPickup(event);
        return event.isCancelled();
    }

    @Test
    void twoRoutineSightReadsMoveToSeparateTicksWithoutChangingTheFairResidentOrder() {
        var third = VillagerResidentViews.view(world, 16, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var crew = List.of(miner, baker, third);
        for (var view : crew) core.perception.scenes.put(view.actorId(), List.of());
        var capture = VillagerResidentViews.capture(1, miner, baker, third);
        var unphased = new VillagerGleaning(core.perception, core.inventory, core.workOutcomes(), lists::wishes,
            released::add, shore, java.util.logging.Logger.getLogger("test"));
        for (long tick : List.of(1L, 11L, 21L)) unphased.tick(tick, capture, Set.of(), Set.of());
        var original = List.copyOf(core.perception.entitySightReads);
        assertEquals(6, original.size());
        core.perception.entitySightReads.clear();

        var clock = new SurveyClock();
        clock.install(gleaning);
        gleaning.tick(1, capture, Set.of(), Set.of());
        assertEquals(2, core.perception.entitySightReads.size(), "cold start keeps both opportunities");
        for (long due : List.of(11L, 21L)) {
            int before = core.perception.entitySightReads.size();
            clock.arrive(due - 2);
            assertEquals(before + 1, core.perception.entitySightReads.size());
            clock.arrive(due - 1);
            assertEquals(before + 2, core.perception.entitySightReads.size());
            clock.arrive(due);
            assertTrue(gleaning.tick(due, capture, Set.of(), Set.of()).isEmpty());
            assertEquals(before + 2, core.perception.entitySightReads.size(), "zero due-tick scans after two complete clear observations");
        }
        assertEquals(original, core.perception.entitySightReads);
        var cancelled = List.copyOf(clock.pending.values());
        gleaning.stop();
        clock.arrive(29);
        cancelled.forEach(Runnable::run);
        assertEquals(original, core.perception.entitySightReads, "a late cancelled callback cannot adopt or inspect");
        assertTrue(released.isEmpty());
    }

    @Test
    void changedWorkersAndEarlierPositiveSightStillUseCurrentOwnerAndOriginalItemAtTheDeadline() {
        var clock = new SurveyClock();
        clock.install(gleaning);
        var capture = VillagerResidentViews.capture(1, miner, baker);
        lists.tick(1, capture);
        core.perception.scenes.put(miner.actorId(), List.of());
        core.perception.scenes.put(baker.actorId(), List.of());
        gleaning.tick(1, capture, Set.of(), Set.of());
        var kind = new ItemKey("minecraft:stone_pickaxe");
        UUID gone = UUID.randomUUID(), current = UUID.randomUUID();
        core.inventory.droppedItems.add(kind);
        core.perception.scenes.put(miner.actorId(), List.of(item(gone, kind.value(), 14, "0")));
        clock.arrive(9);
        clock.arrive(10);
        assertTrue(core.inventory.pickups.isEmpty());
        assertTrue(released.isEmpty());
        core.perception.scenes.put(miner.actorId(), List.of(item(current, kind.value(), 14, "0")));
        clock.arrive(11);
        assertEquals(Set.of(miner.actorId()), gleaning.tick(11, capture, Set.of(), Set.of(baker.actorId())));
        assertEquals(List.of(miner.actorId()), released);
        assertEquals(current, core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        assertEquals(5, core.perception.entitySightReads.size(), "only the selected positive requires another native read");
    }

    @Test
    void unobservedOrStaleSlotsAndNewlyEligibleResidentsKeepTheirFreshDueSearch() {
        var clock = new SurveyClock();
        clock.install(gleaning);
        var capture = VillagerResidentViews.capture(1, miner, baker);
        lists.tick(1, capture);
        core.perception.scenes.put(miner.actorId(), List.of());
        core.perception.scenes.put(baker.actorId(), List.of());
        gleaning.tick(1, capture, Set.of(), Set.of(baker.actorId()));
        // One old eligible body, unavailable during its prospective observation;
        // a second resident is freed before the original deadline.
        core.perception.scenes.remove(miner.actorId());
        clock.arrive(9);
        core.perception.scenes.put(miner.actorId(), List.of());
        int before = core.perception.entitySightReads.size();
        clock.arrive(11);
        gleaning.tick(11, capture, Set.of(), Set.of());
        assertEquals(Set.of(miner.actorId(), baker.actorId()), Set.copyOf(core.perception.entitySightReads.subList(before, before + 2)));
        clock.arrive(19);
        // Core returns the prior tick's snapshot for the second worker.
        clock.now = 20;
        clock.pending.remove(20L).run();
        before = core.perception.entitySightReads.size();
        clock.arrive(21);
        gleaning.tick(21, capture, Set.of(), Set.of());
        assertEquals(before + 1, core.perception.entitySightReads.size());
        clock.arrive(29);
        clock.arrive(30);
        before = core.perception.entitySightReads.size();
        clock.arrive(31);
        assertTrue(gleaning.tick(31, capture, Set.of("village-a"), Set.of()).isEmpty());
        assertEquals(before, core.perception.entitySightReads.size(), "alarms take precedence over both slots");
        assertTrue(gleaning.activeActorIds().isEmpty());

        var partial = new ai.epic.core.api.perception.EntitySightSnapshot(miner.actorId(), List.of(),
            new ai.epic.core.api.perception.ObservationCoverage(24, 24, 0, 0, false),
            Set.of(ai.epic.core.api.perception.ObservationLimitation.UNLOADED_CHUNKS), 29, 49, java.time.Instant.EPOCH);
        assertEquals("incomplete", VillagerGleaningSurvey.result(miner.actorId(), 29, 31, partial));
    }

    @Test
    void anUnagreedPlayerThrownWantedToolIsLeftForItsOriginalDropper() {
        var tool = new ItemKey("minecraft:stone_pickaxe");
        var dropped = UUID.randomUUID();
        var capture = VillagerResidentViews.capture(1, miner);
        core.inventory.droppedItems.add(tool);
        lists.tick(1, capture);
        core.perception.scenes.put(miner.actorId(), List.of(new VisibleEntityFact(dropped, Optional.empty(),
            VillagerGleaning.ITEM_TYPE, position(14), Optional.empty(),
            Map.of("item", tool.value(), "count", "1", "pickup_delay", "0", "thrower", "player"), false)));

        assertTrue(gleaning.tick(1, capture, Set.of(), Set.of()).isEmpty(),
            "a personal wish for the player's tool gives no right to take it");
        assertTrue(core.inventory.pickups.isEmpty());
        assertTrue(released.isEmpty());
    }

    @Test
    void aWishedForWorldDropWhoseOriginBecomesPlayerPropertyIsRefusedAtPhysicalPickup() {
        var tool = new ItemKey("minecraft:stone_pickaxe");
        var dropped = UUID.randomUUID();
        var capture = VillagerResidentViews.capture(1, miner);
        core.inventory.droppedItems.add(tool);
        lists.tick(1, capture);
        java.util.function.Function<String,VisibleEntityFact> seen = origin -> new VisibleEntityFact(
            dropped, Optional.empty(), VillagerGleaning.ITEM_TYPE, position(14), Optional.empty(),
            Map.of("item", tool.value(), "count", "1", "pickup_delay", "0", "thrower", origin), false);
        core.perception.scenes.put(miner.actorId(), List.of(seen.apply("none")));
        assertEquals(Set.of(miner.actorId()), gleaning.tick(1, capture, Set.of(), Set.of()));
        assertEquals(Optional.of(dropped), core.inventory.pickups.getLast().exactItemEntity());

        core.perception.scenes.put(miner.actorId(), List.of(seen.apply("player")));
        var body = miner.snapshot().providerKey();
        var mannequin = VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class,
            UUID.fromString(body.value()), org.bukkit.entity.EntityType.MANNEQUIN);
        var item = VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class, dropped, org.bukkit.entity.EntityType.ITEM);
        var request = core.inventory.lastPickupId();
        core.inventory.pickupStates.put(request, ai.epic.core.api.inventory.PickupState.APPROACHING);
        var otherOperation = new org.bukkit.event.entity.EntityPickupItemEvent(mannequin, item, 0);
        gleaning.onStorePickup(otherOperation);
        assertFalse(otherOperation.isCancelled(), "a pending glean cannot claim another owner's native event");
        core.inventory.pickupStates.put(request, ai.epic.core.api.inventory.PickupState.COMMITTING);
        var event = new org.bukkit.event.entity.EntityPickupItemEvent(mannequin, item, 0);
        gleaning.onStorePickup(event);
        assertTrue(event.isCancelled(), "fresh positive player provenance overrides the earlier visible world origin");
    }

    @Test
    void villageStockPickupRechecksMergedPlayerOriginOnItsExactNativeBodyAndTarget() {
        var wool = new ItemKey("minecraft:white_wool");
        var id = UUID.randomUUID();
        var capture = VillagerResidentViews.capture(1,miner);
        var body = miner.snapshot().providerKey();
        var otherBody = ai.epic.core.api.actor.ActorProviderKey.paperMannequin(UUID.randomUUID());
        gleaning.storing(new VillagerGleaning.VillageGoods() {
            public boolean takes(VillagerResidentView view,ItemKey key) { return wool.equals(key); }
            public Optional<ai.epic.core.api.WorldPosition> chest(VillagerResidentView view) { return Optional.empty(); }
        });
        core.inventory.droppedItems.add(wool);
        lists.tick(1,capture);
        java.util.function.Function<String,VisibleEntityFact> drop = origin -> new VisibleEntityFact(id,Optional.empty(),
            VillagerGleaning.ITEM_TYPE,position(14),Optional.empty(),Map.of("item",wool.value(),"count","3","pickup_delay","0","thrower",origin),false);
        core.perception.scenes.put(miner.actorId(),List.of(drop.apply("none")));
        assertEquals(Set.of(miner.actorId()),gleaning.tick(1,capture,Set.of(),Set.of()));
        assertEquals(List.of(miner.actorId()), core.perception.entitySightReads);
        core.inventory.pickupStates.put(core.inventory.lastPickupId(), ai.epic.core.api.inventory.PickupState.COMMITTING);
        assertTrue(gleaning.allowsGleanPickup(body,id,false, () -> true));
        assertEquals(List.of(miner.actorId(), miner.actorId()), core.perception.entitySightReads,
            "the actual pickup event rereads sight for the original body");
        assertTrue(core.perception.sceneReads.isEmpty());
        assertFalse(gleaning.allowsGleanPickup(body,id,true, () -> true));
        core.perception.scenes.put(miner.actorId(),List.of(drop.apply("player")));
        var mannequin=VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class,UUID.fromString(body.value()),
            org.bukkit.entity.EntityType.MANNEQUIN);
        var ground=VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class,id,org.bukkit.entity.EntityType.ITEM);
        var event=new org.bukkit.event.entity.EntityPickupItemEvent(mannequin,ground,0);
        gleaning.onStorePickup(event);
        assertTrue(event.isCancelled());
        assertFalse(gleaning.allowsGleanPickup(body,id,false, () -> true));
        assertTrue(gleaning.allowsGleanPickup(otherBody,id,false, () -> true));
        assertTrue(gleaning.allowsGleanPickup(body,UUID.randomUUID(),false, () -> true));
        var other = UUID.randomUUID();
        core.perception.scenes.put(miner.actorId(),List.of(item(other, wool.value(), 14, "0")));
        assertFalse(gleaning.allowsGleanPickup(body,id,false, () -> true), "the hidden or gone original cannot be replaced by a visible lookalike");
        core.perception.scenes.remove(miner.actorId());
        assertFalse(gleaning.allowsGleanPickup(body,id,false, () -> true), "an unavailable original sight cannot release the claim");
        core.perception.scenes.put(miner.actorId(),List.of(drop.apply("actor")));
        assertTrue(gleaning.allowsGleanPickup(body,id,false, () -> true));
        core.inventory.committing=true;
        gleaning.stop();
        assertFalse(gleaning.allowsGleanPickup(body,id,false, () -> true), "parked original still committing in Core");
        var request=core.inventory.lastPickupId();
        core.inventory.pickupStates.put(request,ai.epic.core.api.inventory.PickupState.CANCELLED);
        gleaning.tick(100,capture,Set.of(miner.villageKey()),Set.of());
        assertTrue(gleaning.allowsGleanPickup(body,id,true, () -> true), "terminal original no longer owns this event");
    }

    @Test
    void anAlarmKeepsTheOriginalCommittingPickupUntilItEnds() {
        final var original = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(original, "minecraft:stone_pickaxe", 14, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.tick(1L, capture, Set.of(), Set.of()));
        this.core.inventory.committing = true;
        final var request = this.core.inventory.lastPickupId();
        this.core.inventory.pickupStates.put(request, ai.epic.core.api.inventory.PickupState.COMMITTING);
        assertTrue(this.gleaning.tick(2L, capture, Set.of(this.miner.villageKey()), Set.of()).isEmpty());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds());
        assertEquals(1, this.core.inventory.pickups.size());
        this.core.inventory.completePickup(1);
        this.gleaning.tick(3L, capture, Set.of(this.miner.villageKey()), Set.of());
        assertTrue(this.gleaning.activeActorIds().isEmpty());
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @Test
    void aHeldResidentsPickupIsCancelledInCoreAndFreesItAtOnce() {
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(UUID.randomUUID(), "minecraft:stone_pickaxe", 14.0D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds());

        assertTrue(this.gleaning.preempt(this.miner.actorId(), 2L));
        assertEquals(List.of(this.core.inventory.lastPickupId()), this.core.inventory.cancelled);
        assertTrue(this.gleaning.activeActorIds().isEmpty());
    }

    @Test
    void anItemCoreSaysLiesAtNoStandingPlaceIsPassedOverNotAskedAgainEveryFewSeconds() {
        // Core, live 2026-11-13 23:39: an item on a counter, in a fixture or floating in deep water is refused at submission.
        final UUID onTheCounter = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(onTheCounter, "minecraft:stone_pickaxe", 14.0D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        this.core.inventory.pickupRefusal = VillagerGleaning.NOT_AT_A_STANDING_PLACE;
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickupsAsked);
        for (long tick = 1L + VillagerGleaning.CHECK_PERIOD_TICKS; tick < VillagerGleaning.OUT_OF_REACH_TICKS; tick += 100L) {
            this.gleaning.tick(tick, capture, Set.of(), Set.of());
        }
        assertEquals(1, this.core.inventory.pickupsAsked, "passed over while it lies there");

        this.core.inventory.pickupRefusal = null;
        this.gleaning.tick(1L + VillagerGleaning.OUT_OF_REACH_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.pickupsAsked, "and looked at again once an item would be gone");
    }

    @Test
    void aStackThatDoesNotFitDoesNotHideTheNextOriginalItem() {
        final UUID nearer = UUID.randomUUID();
        final UUID farther = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            item(nearer, "minecraft:stone_pickaxe", 14, "0"),
            item(farther, "minecraft:stone_pickaxe", 15, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.core.inventory.pickupRefusal = "inventory_full";
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickupsAsked);
        this.core.inventory.pickupRefusal = null;
        this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());

        assertEquals(farther, this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
    }

    @Test
    void aBreakOriginRefusalLeavesTheOriginalAloneAndLetsAnotherItemBeCollected() {
        final UUID rejected = UUID.randomUUID();
        final UUID eligible = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            item(rejected, "minecraft:stone_pickaxe", 14, "0"),
            item(eligible, "minecraft:stone_pickaxe", 15, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.core.inventory.pickupRefusal = "break_origin_changed";
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickupsAsked);

        this.core.inventory.pickupRefusal = null;
        this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());

        assertEquals(eligible, this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
    }

    @Test
    void aWorkHoldDefersTheExactPickupUntilTheNextFreeCheck() {
        final UUID original = UUID.randomUUID();
        final var worker = this.miner.actorId();
        this.core.perception.scenes.put(worker, List.of(item(original, "minecraft:stone_pickaxe", 14, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        assertTrue(this.gleaning.tick(1L, capture, Set.of(), Set.of(worker)).isEmpty());
        assertTrue(this.core.perception.entitySightReads.isEmpty(), "a held worker does not survey for pickups");
        assertTrue(this.released.isEmpty(), "the work hold is not released by gleaning");
        assertEquals(0, this.core.inventory.pickupsAsked);

        assertEquals(Set.of(worker),
            this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of()));
        assertEquals(original, this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(1, this.core.inventory.pickupsAsked);
    }

    @Test
    void aNativeNavigationHoldKeepsTheExactPickupAvailableForTheNextFreeCheck() {
        final UUID original = UUID.randomUUID();
        final var worker = this.miner.actorId();
        this.core.perception.scenes.put(worker, List.of(item(original, "minecraft:stone_pickaxe", 14, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        final var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        this.gleaning.navigating(actor -> actor.equals(worker) && active.get());

        assertTrue(this.gleaning.tick(1L, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(0, this.core.inventory.pickupsAsked);
        active.set(false);

        assertEquals(Set.of(worker),
            this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of()));
        assertEquals(original, this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
    }

    @Test
    void aReservedBreakDropStaysWithItsOwnerUntilReleased() {
        final UUID original = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(original, "minecraft:stone_pickaxe", 14, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final var reserved = new java.util.HashSet<>(Set.of(original));
        this.gleaning.reservedItems(() -> Set.copyOf(reserved));
        final var capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        assertTrue(this.gleaning.tick(1L, capture, Set.of(), Set.of()).isEmpty());
        assertTrue(this.core.inventory.pickups.isEmpty());
        reserved.clear();

        assertEquals(Set.of(this.miner.actorId()),
            this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of()));
        assertEquals(Optional.of(original), this.core.inventory.pickups.getLast().exactItemEntity());
    }

    @Test
    void picksUpTheNearestNeededItemItSeesAndWaitsForThePickup() {
        final UUID pickaxe = UUID.randomUUID();
        final UUID far = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            item(far, "minecraft:stone_pickaxe", 20.0D, "0"),
            item(pickaxe, "minecraft:stone_pickaxe", 14.0D, "0"),
            item(UUID.randomUUID(), "minecraft:gravel", 11.0D, "0"),
            item(UUID.randomUUID(), "minecraft:bread", 12.0D, "40")
        ));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        assertTrue(this.gleaning.tick(1L, capture, Set.of("village-a"), Set.of()).isEmpty());
        assertEquals(Set.of(this.miner.actorId()),
            this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of()));
        assertEquals(List.of(this.miner.actorId()), this.core.perception.entitySightReads);
        assertTrue(this.core.perception.sceneReads.isEmpty(), "a visible exact item needs no surrounding block scene");
        assertEquals(Optional.of(pickaxe), this.core.inventory.pickups.getLast().exactItemEntity());
        assertEquals(List.of(this.miner.actorId()), this.released);
        assertEquals(Optional.of(new ItemKey("minecraft:stone_pickaxe")), this.core.inventory.pickups.getLast().preferredItem());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds());

        this.core.inventory.completePickup(1);
        this.gleaning.tick(2L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertTrue(this.gleaning.activeActorIds().isEmpty());
    }

    @Test
    void aPartialMobDropPickupLogsOnlyTheCreditedAmount() {
        // Minds, as director, 2026-11-15: so string from spiders can be seen, or seen to be missing.
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Logger logger = java.util.logging.Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerGleaning gleaner = new VillagerGleaning(this.core.perception, this.core.inventory, this.core.workOutcomes(),
            this.lists::wishes, this.released::add, this.shore, logger);
        gleaner.storing(new VillagerGleaning.VillageGoods() {
            @Override
            public boolean takes(final VillagerResidentView view, final ItemKey item) {
                return item.value().equals("minecraft:string");
            }

            @Override
            public Optional<WorldPosition> chest(final VillagerResidentView view) {
                return Optional.of(VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D));
            }
        });
        this.core.perception.scenes.put(this.miner.actorId(), List.of(new VisibleEntityFact(UUID.randomUUID(), Optional.empty(),
            VillagerGleaning.ITEM_TYPE, position(14.0D), Optional.empty(),
            Map.of("item", "minecraft:string", "count", "2", "pickup_delay", "0", "thrower", "none"), false)));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:string"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        gleaner.tick(1L, capture, Set.of(), Set.of());
        this.core.inventory.completePickup(1);
        gleaner.tick(2L, capture, Set.of(), Set.of());
        assertTrue(said.stream().anyMatch(line -> line.startsWith("Picked up a mob's drop: ") && line.contains("minecraft:string x1 at ")), said.toString());
    }

    @Test
    void holdsAResidentPastTheTimeoutWhileCoreStillRunsItsPickup() {
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(UUID.randomUUID(), "minecraft:stone_pickaxe", 14.0D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        final UUID request = this.core.inventory.lastPickupId();
        this.core.inventory.pickupStates.put(request, ai.epic.core.api.inventory.PickupState.PLANNING);

        this.gleaning.tick(2L + VillagerGleaning.PICKUP_TIMEOUT_TICKS, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds(), "Core's walk still holds its route");

        this.core.inventory.pickupStates.put(request, ai.epic.core.api.inventory.PickupState.FAILED);
        this.gleaning.tick(3L + VillagerGleaning.PICKUP_TIMEOUT_TICKS, capture, Set.of(), Set.of());
        assertTrue(this.gleaning.activeActorIds().isEmpty());
    }

    @Test
    void leavesAnItemBesideAHostileMobAndNeverSendsTwoResidentsForOneItem() {
        final UUID pickaxe = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            item(pickaxe, "minecraft:stone_pickaxe", 14.0D, "0"),
            new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), "minecraft:zombie", position(20.0D),
                Optional.empty(), Map.of("hostile", "true"), false)
        ));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, this.baker);
        this.lists.tick(1L, capture);
        assertTrue(this.gleaning.tick(1L, capture, Set.of(), Set.of()).isEmpty());

        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(pickaxe, "minecraft:stone_pickaxe", 14.0D, "0")));
        this.core.perception.scenes.put(this.baker.actorId(), List.of(item(pickaxe, "minecraft:stone_pickaxe", 14.0D, "0")));
        final Set<?> started = this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, started.size());
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 5})
    void whatNobodyWishesForIsPickedUpInTheVillageAndCarriedToTheChest(final int pickedUp) {
        final ItemKey wool = new ItemKey("minecraft:white_wool");
        final java.util.Set<ItemKey> taken = new java.util.HashSet<>(Set.of(wool));
        this.gleaning.storing(new VillagerGleaning.VillageGoods() {
            @Override
            public boolean takes(final VillagerResidentView view, final ItemKey item) {
                return taken.contains(item);
            }

            @Override
            public Optional<WorldPosition> chest(final VillagerResidentView view) {
                return Optional.of(VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D));
            }
        });
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), VillagerGleaning.ITEM_TYPE, position(14.0D), Optional.empty(),
                Map.of("item", "minecraft:white_wool", "count", "5", "pickup_delay", "0", "thrower", "none"), false),
            new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), VillagerGleaning.ITEM_TYPE, position(11.0D), Optional.empty(),
                Map.of("item", "minecraft:white_wool", "count", "9", "pickup_delay", "0", "thrower", "player"), false),
            new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), VillagerGleaning.ITEM_TYPE, position(11.5D), Optional.empty(),
                Map.of("item", "minecraft:white_wool", "count", "9", "pickup_delay", "0"), false),
            new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), VillagerGleaning.ITEM_TYPE, position(11.2D), Optional.empty(),
                Map.of("item", "minecraft:white_wool", "count", "9", "pickup_delay", "0", "thrower", "other"), false),
            item(UUID.randomUUID(), "minecraft:rotten_flesh", 13.0D, "0")));
        this.core.inventory.droppedItems.add(wool);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.tick(1L, capture, Set.of(), Set.of()));
        assertEquals(Optional.of(wool), this.core.inventory.pickups.getLast().preferredItem(), "not the flesh, which the village does not store");
        assertEquals(5, this.core.inventory.pickups.getLast().maximumAmount(), "nor the nearer wool a player threw, nor one whose thrower is unknown");

        this.core.inventory.completePickup(pickedUp);
        // Same-kind goods obtained separately before the scheduler adopts the receipt.
        this.core.inventory.carry(this.miner.actorId(), wool.value(), 5);
        this.gleaning.tick(2L, capture, Set.of(), Set.of());
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(pickedUp, this.core.inventory.transfers.getLast().amount());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds(), "driven until the chest trip ends");
        this.core.inventory.committing = true;
        long deadline = 2L + VillagerGleaning.STORE_TIMEOUT_TICKS;
        this.gleaning.tick(deadline, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.miner.actorId()), this.gleaning.activeActorIds(),
            "deadline cannot release a resident while Core is committing the deposit");
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(1, this.core.inventory.pickups.size());

        this.core.perception.scenes.remove(this.miner.actorId());
        this.core.inventory.committing = false;
        this.core.inventory.completeTransfer();
        this.gleaning.tick(deadline + 1L, capture, Set.of(), Set.of());
        assertTrue(this.gleaning.activeActorIds().isEmpty());
    }

    @Test
    void anItemOffTheVillagesHeightBandIsLeft() {
        // Minds, as director, 2026-11-15: no walking owner leaves the band; items drift down slopes and streams.
        final UUID high = UUID.randomUUID();
        final UUID level = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            new VisibleEntityFact(high, Optional.empty(), VillagerGleaning.ITEM_TYPE, VillagerCoreApiFixture.position(10.5D, 64.0D + 13.0D, 0.5D),
                Optional.empty(), Map.of("item", "minecraft:stone_pickaxe", "count", "1", "pickup_delay", "0", "thrower", "none"), false),
            item(level, "minecraft:stone_pickaxe", 25.0D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(Optional.of(level), this.core.inventory.pickups.getLast().exactItemEntity(),
            "not the nearer pickaxe thirteen above the village's height");
    }

    @Test
    void anItemAtALakesEdgeIsLeft() {
        // Minds, as director, 2026-11-15: no gleaner is sent to a lake's edge, as no stroll ends there.
        final UUID onTheBank = UUID.randomUUID();
        final UUID inland = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(
            item(onTheBank, "minecraft:stone_pickaxe", 12.0D, "0"),
            item(inland, "minecraft:stone_pickaxe", 20.0D, "0")));
        this.water.add("13,1");
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.gleaning.tick(1L, capture, Set.of(), Set.of());
        assertEquals(Optional.of(inland), this.core.inventory.pickups.getLast().exactItemEntity(),
            "not the nearer pickaxe on the bank of deep water");
    }

    private VisibleEntityFact item(final UUID id, final String key, final double x, final String delay) {
        return new VisibleEntityFact(id, Optional.empty(), VillagerGleaning.ITEM_TYPE, position(x), Optional.empty(),
            Map.of("item", key, "count", "1", "pickup_delay", delay, "thrower", "none"), false);
    }

    private WorldPosition position(final double x) {
        return VillagerCoreApiFixture.position(x, 64.0D, 0.5D);
    }

    @Test
    void anItemLyingOnAFieldIsLeftToWhoeverFarms() {
        this.world.set(14, 63, 0, org.bukkit.Material.FARMLAND);
        assertTrue(VillagerGleaning.onAField(this.world.world(), this.position(14.2D)), "over farmland");
        assertTrue(VillagerGleaning.onAField(this.world.world(), VillagerCoreApiFixture.position(14.2D, 63.94D, 0.5D)), "resting in it");
        assertTrue(!VillagerGleaning.onAField(this.world.world(), this.position(16.2D)));
        // The miner needs a pickaxe; the only one lies on the field.
        final UUID pickaxe = UUID.randomUUID();
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(pickaxe, "minecraft:stone_pickaxe", 14.2D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:stone_pickaxe"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        assertTrue(this.gleaning.tick(1L, capture, Set.of(), Set.of()).isEmpty(), "nobody but a farmer walks onto the crops for it");
        assertTrue(this.core.inventory.pickups.isEmpty());

        // A farmer wants seed; seed on its own field it does fetch.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 15, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.world.set(15, 63, 0, org.bukkit.Material.GRASS_BLOCK);
        final var seed = UUID.randomUUID();
        this.core.perception.scenes.put(farmer.actorId(), List.of(item(seed, "minecraft:wheat_seeds", 14.8D, "0")));
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:wheat_seeds"));
        final VillagerResidentCapture farming = VillagerResidentViews.capture(2L, farmer);
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, farming);
        assertEquals(Set.of(farmer.actorId()), this.gleaning.tick(1L + VillagerGleaning.CHECK_PERIOD_TICKS, farming, Set.of(), Set.of()));
        final var request = this.core.inventory.pickups.getLast();
        assertEquals(Optional.of(seed), request.exactItemEntity());
        assertEquals(1, this.core.inventory.pickupStances.size());
        final var stance = this.core.inventory.pickupStances.getFirst();
        assertEquals(this.position(15.5D), stance.feet());
        assertEquals(Set.of("minecraft:farmland"), stance.forbiddenSupportKeys());
        final var feet = new org.bukkit.Location(world.world(), 15.5D, 64, 0.5D);
        final var drop = new org.bukkit.Location(world.world(), 14.8D, 64, 0.5D);
        final var body = locatedEntity(org.bukkit.entity.LivingEntity.class, UUID.fromString(farmer.snapshot().providerKey().value()),
            org.bukkit.entity.EntityType.MANNEQUIN, feet);
        final var stack = locatedEntity(org.bukkit.entity.Item.class, seed, org.bukkit.entity.EntityType.ITEM, drop);
        this.core.inventory.pickupStates.put(this.core.inventory.lastPickupId(), ai.epic.core.api.inventory.PickupState.COMMITTING);
        final var safe = new org.bukkit.event.entity.EntityPickupItemEvent(body, stack, 0);
        this.gleaning.onStorePickup(safe);
        assertFalse(safe.isCancelled());
        feet.setX(15.1D);
        final var overlap = new org.bukkit.event.entity.EntityPickupItemEvent(body, stack, 0);
        this.gleaning.onStorePickup(overlap);
        assertTrue(overlap.isCancelled(), "one edge of the original body's footprint is now over the crop");
        feet.setX(15.5D);
        drop.setX(13.9D);
        final var drifted = new org.bukkit.event.entity.EntityPickupItemEvent(body, stack, 0);
        this.gleaning.onStorePickup(drifted);
        assertTrue(drifted.isCancelled());
        drop.setX(14.8D);
        this.world.set(15, 63, 0, org.bukkit.Material.FARMLAND);
        final var tilled = new org.bukkit.event.entity.EntityPickupItemEvent(body, stack, 0);
        this.gleaning.onStorePickup(tilled);
        assertTrue(tilled.isCancelled(), "even an unchanged pose needs a current dry standing place");
    }

    @Test
    void distantFieldDropCannotWalkTheFarmerOntoFarmlandOrHideAnotherSafeDrop() {
        this.world.set(14, 63, 0, org.bukkit.Material.FARMLAND);
        var farmer = VillagerResidentViews.view(world, 16, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1, farmer);
        var seed = UUID.randomUUID();
        var drySeed = UUID.randomUUID();
        core.inventory.droppedItems.add(new ItemKey("minecraft:wheat_seeds"));
        lists.tick(1, capture);
        core.perception.scenes.put(farmer.actorId(), List.of(item(seed, "minecraft:wheat_seeds", 14.6D, "0")));
        assertTrue(gleaning.tick(1, capture, Set.of(), Set.of()).isEmpty());
        assertTrue(core.inventory.pickups.isEmpty());
        assertTrue(released.isEmpty());
        core.perception.scenes.put(farmer.actorId(), List.of(item(seed, "minecraft:wheat_seeds", 14.6D, "0"),
            item(drySeed, "minecraft:wheat_seeds", 19.5D, "0")));
        assertEquals(Set.of(farmer.actorId()), gleaning.tick(11, capture, Set.of(), Set.of()));
        assertEquals(Optional.of(drySeed), core.inventory.pickups.getLast().exactItemEntity());
        assertTrue(core.inventory.pickups.getLast().radiusBlocks() > 1.5D, "ordinary dry-ground gleaning retains its approach");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
    void distantFarmerRequestsOneProtectedRouteToTheOriginalFromAFractionalBank(ai.epic.villagers.storage.VillagerDatabase database) {
        var logger = java.util.logging.Logger.getLogger("test");
        var ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 0L, logger);
        var physical = new VillagerObligationReads(ledger).inventory(core.inventory, actor -> Optional.empty());
        var gleaner = new VillagerGleaning(core.perception, physical, core.workOutcomes(), lists::wishes, released::add, shore, logger);
        var farmer = VillagerResidentViews.view(world, 21, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1, farmer);
        var seed = UUID.randomUUID();
        world.set(14, 63, 0, org.bukkit.Material.FARMLAND);
        world.set(15, 63, 0, org.bukkit.Material.DIRT_PATH);
        core.inventory.droppedItems.add(new ItemKey("minecraft:wheat_seeds"));
        core.perception.scenes.put(farmer.actorId(), List.of(item(seed, "minecraft:wheat_seeds", 14.8D, "0")));
        lists.tick(1, capture);
        assertEquals(Set.of(farmer.actorId()), gleaner.tick(1, capture, Set.of(), Set.of()));
        assertEquals(1, core.inventory.pickupStances.size(), "a distant field original must never enter an unrestricted approach");
        var stance = core.inventory.pickupStances.getFirst();
        assertEquals(VillagerCoreApiFixture.position(15.5D, 63.9375D, 0.5D), stance.feet());
        assertEquals(Set.of("minecraft:farmland"), stance.forbiddenSupportKeys());
        var pickup = core.inventory.pickups.getFirst();
        assertEquals(Optional.of(seed), pickup.exactItemEntity());
        assertTrue(pickup.radiusBlocks() >= 6.7D);
        var request = core.inventory.lastPickupId();
        assertTrue(gleaner.preempt(farmer.actorId(), 2));
        assertEquals(List.of(request), core.inventory.cancelled);
        assertEquals(0, core.inventory.count(farmer.actorId(), "minecraft:wheat_seeds"));
    }

    @Test
    void noUnrestrictedFallbackOnRejectedFieldApproachOrUnloadedNegativeBank() {
        var farmer = VillagerResidentViews.view(world, -11, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1, farmer);
        var seed = UUID.randomUUID();
        world.set(-16, 63, 0, org.bukkit.Material.FARMLAND);
        world.set(-17, 63, 0, org.bukkit.Material.STONE_SLAB);
        world.set(-17, 62, 0, org.bukkit.Material.STONE);
        core.inventory.droppedItems.add(new ItemKey("minecraft:wheat_seeds"));
        core.perception.scenes.put(farmer.actorId(), List.of(item(seed, "minecraft:wheat_seeds", -15.8D, "0")));
        lists.tick(1, capture);
        world.unloadedChunks.add("-2,0");
        assertTrue(gleaning.tick(1, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(0, core.inventory.pickupsAsked);
        world.unloadedChunks.clear();
        core.inventory.pickupRefusal = "route_has_no_permitted_support";
        assertTrue(gleaning.tick(11, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(1, core.inventory.pickupsAsked);
        assertEquals(1, core.inventory.pickupStances.size());
        assertEquals(VillagerCoreApiFixture.position(-16.5D, 63.5D, 0.5D), core.inventory.pickupStances.getFirst().feet());
        assertTrue(core.inventory.pickups.isEmpty());
    }

    private static <T> T locatedEntity(Class<T> type, UUID id, org.bukkit.entity.EntityType kind, org.bukkit.Location location) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getType" -> kind;
                case "getLocation" -> location;
                case "getWidth" -> 0.6D;
                case "isOnGround" -> true;
                case "getOwner" -> null;
                default -> throw new AssertionError(method.getName());
            }));
    }

    @Test
    void anItemLyingInABerryBushIsLeft() {
        final VillagerWorldFixture field = new VillagerWorldFixture();
        field.set(3, 64, 0, org.bukkit.Material.SWEET_BERRY_BUSH);
        assertTrue(VillagerGleaning.harmful(field.world(), ai.epic.villagers.VillagerCoreApiFixture.position(3.4D, 64.0D, 0.6D)));
        assertTrue(!VillagerGleaning.harmful(field.world(), ai.epic.villagers.VillagerCoreApiFixture.position(5.4D, 64.0D, 0.6D)));
        assertTrue(VillagerGleaning.harmful(field.world(), ai.epic.villagers.VillagerCoreApiFixture.position(5.4D, 50.0D, 0.6D)),
            "an item at the bottom of a shaft, 14 below the ground beside it, is left");
    }

    @Test
    void picksUpWhatAVillageNeighbourNeeds() {
        final VillagerResidentView carpenter = VillagerResidentViews.view(
            this.world, 14, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        final ItemKey string = new ItemKey("minecraft:string");
        final ai.epic.villagers.api.VillagerWish need = new ai.epic.villagers.api.VillagerWish(
            ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.BUILDING,
            List.of(string), 3, 0, "a crafter keeps string for a guard's bow");
        final VillagerWishlists neighbourly = new VillagerWishlists(this.core.inventory, actorId -> true,
            actorId -> actorId.equals(carpenter.actorId()) ? List.of(need) : List.of());
        final VillagerGleaning gleaner = new VillagerGleaning(
            this.core.perception, this.core.inventory, this.core.workOutcomes(), neighbourly::wishes,
            this.released::add, this.shore, java.util.logging.Logger.getLogger("test")
        );
        this.core.perception.scenes.put(this.miner.actorId(), List.of(item(UUID.randomUUID(), "minecraft:string", 14.0D, "0")));
        this.core.inventory.droppedItems.add(string);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, carpenter);
        neighbourly.tick(1L, capture);

        assertEquals(Set.of(this.miner.actorId()), gleaner.tick(1L, capture, Set.of(), Set.of()));
        assertEquals(Optional.of(string), this.core.inventory.pickups.getLast().preferredItem());
    }
}
