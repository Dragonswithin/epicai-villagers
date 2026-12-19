package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.ExchangeStatus;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGifts} and {@link VillagerNeedsPolicy#spare}: a resident that needs
 * food gets what it misses from the neighbour that can spare it, through Core's one-request
 * hand-over with the giver walking, the giver's and the receiver's routes released first; a
 * neighbour keeps what its own role wants; both are driven until the exchange ends, which is then
 * reported as an occasion for the two to talk (but not a cancelled one); and spare counts food beyond 16 across
 * kinds and a second tool of a family; a neighbour with no food at all is fed from anything above a
 * giver's own need; an alarm cancels a hand-over under way, and so does a conversation hold on either
 * side unless Core says it is committing; and the giver's generosity disposition
 * moves what it shares (nothing at 0.0, food down to its own need at 1.0).
 * The planks a resident wants for its door are handed over; logs and dirt for a door are not. One on a hunger break
 * short of the edge is handed any need and gives only to a neighbour already beside it or to food work; one at the
 * edge is handed food only and gives nothing. The bread material case distinguishes wheat from an
 * unrelated construction need beyond the hunger break walk limit. A pen gate can be given once the
 * requesting farmer finishes its other work or safely walks into range. A first need with no giver is said once while its reason stays.
 * A weapon or armour a crafter made for one guard is handed to that guard, want or need, and to no other.
 */
final class VillagerGiftsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView hungry = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<ExchangeRequest> exchanges = new ArrayList<>();
    private final List<ActorId> released = new ArrayList<>();
    private final List<ExchangeRequestId> cancelled = new ArrayList<>();
    private ai.epic.core.api.ApiOutcome cancelOutcome = ai.epic.core.api.ApiOutcome.NOT_FOUND;
    private final Map<ActorId, Double> generosity = new java.util.HashMap<>();
    private final Map<ActorId, List<VillagerWish>> materialWishes = new java.util.HashMap<>();
    private final VillagerWishlists lists = new VillagerWishlists(this.core.inventory, actorId -> true,
        actorId -> this.materialWishes.getOrDefault(actorId, List.of()));
    private final VillagerGifts gifts = new VillagerGifts(new TradeService() {
        @Override
        public ApiResult<ExchangeRequestId> exchange(final ExchangeRequest request) {
            VillagerGiftsTest.this.exchanges.add(request);
            return ApiResult.accepted(request.requestId());
        }

        @Override
        public ApiResult<ExchangeStatus> status(final ExchangeRequestId requestId) {
            return ApiResult.failure(ai.epic.core.api.ApiOutcome.NOT_FOUND, "exchange_not_found", "fixture");
        }

        @Override
        public ApiResult<ExchangeStatus> cancel(final ai.epic.core.api.PluginKey submitter, final ExchangeRequestId requestId) {
            VillagerGiftsTest.this.cancelled.add(requestId);
            return ApiResult.failure(VillagerGiftsTest.this.cancelOutcome, "fixture_cancel", "fixture");
        }

        @Override
        public ApiResult<CompletedTradeRecord> completed(final ExchangeRequestId requestId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<List<CompletedTradeRecord>> history(final ActorId actorId, final int maxResults) {
            throw new UnsupportedOperationException();
        }
    }, this.core.inventory, this.core.workOutcomes(), this.lists::wishes, actorId -> Set.of(), this.released::add,
        actorId -> this.generosity.getOrDefault(actorId, 0.5D), Logger.getLogger("test"));

    @Test
    void oneSparePickaxeIsAvailableOnlyAtAGenerosityThatSharesIt() {
        final var pickaxe = new ItemKey("minecraft:wooden_pickaxe");
        final var need = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(pickaxe), 1, 0, "a miner needs a pickaxe");
        final var miner = VillagerResidentViews.view(this.world, 11, "miner",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(this.hungry.actorId(), pickaxe.value(), 1);
        this.generosity.put(this.hungry.actorId(), 0.1D);
        assertFalse(this.gifts.canGiveTool(this.hungry, miner, need));
        this.gifts.madeFor((giver, receiver, item) -> giver.equals(this.hungry.actorId())
            && receiver.equals(miner.actorId()) && item.equals(pickaxe));
        assertTrue(this.gifts.canGiveTool(this.hungry, miner, need));
        assertFalse(this.gifts.canGiveTool(this.hungry, this.farmer, need));
        this.gifts.madeFor((giver, receiver, item) -> false);
        this.generosity.put(this.hungry.actorId(), 0.5D);
        assertTrue(this.gifts.canGiveTool(this.hungry, miner, need));
        assertTrue(this.exchanges.isEmpty());
    }

    @Test
    void aSmelterKeepsItsInputFromAnotherSmelterButACarrierHandsItOver() {
        // Live 2026-12-01 on the test server: one raw iron went from smelter to smelter for fifteen minutes and was never smelted.
        final var raw = new ItemKey("minecraft:raw_iron");
        final var input = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(raw), 1, 0,
            VillagerSmelting.INPUT_NEED + "minecraft:iron_ingot");
        final var holder = VillagerResidentViews.view(this.world, 11, "blacksmith",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var other = VillagerResidentViews.view(this.world, 12, "stone_mason",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(holder.actorId(), raw.value(), 1);
        this.core.inventory.carry(this.farmer.actorId(), raw.value(), 1);
        this.generosity.put(holder.actorId(), 1.0D);
        this.generosity.put(this.farmer.actorId(), 1.0D);
        assertFalse(this.gifts.canGiveTool(holder, other, input), "a smelter keeps the input it holds");
        assertTrue(this.gifts.canGiveTool(this.farmer, other, input), "anyone else carrying it hands it to the smelter");
    }

    @Test
    void aWoodenPickaxeUpgradeIsHandedToTheResidentWhoOrderedIt() {
        final var copper = new ItemKey("minecraft:copper_pickaxe");
        final var miner = VillagerResidentViews.view(this.world, 11, "miner",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.carry(this.hungry.actorId(), copper.value(), 1);
        this.generosity.put(this.hungry.actorId(), 0.1D);
        final var capture = VillagerResidentViews.capture(1L, this.hungry, miner);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty());

        this.gifts.madeFor((giver, receiver, item) -> giver.equals(this.hungry.actorId())
            && receiver.equals(miner.actorId()) && item.equals(copper));
        this.gifts.tick(121L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        assertEquals(List.of(new ExchangeLine(copper, 1)), this.exchanges.getFirst().firstToSecond());
        assertEquals(miner.actorId().toString(), this.exchanges.getFirst().second().stableId());
    }

    @Test
    void armourACrafterMadeForAGuardIsHandedToThatGuardAndToNoOther() {
        // "Night guards first": "Gear made for a guard is handed to that guard". Live 2026-11-29 on
        // the test server: "iron_boots for Hazel", a night guard, was never handed over, went to a chest, and Ada, a day guard, put
        // it on.
        final var boots = new ItemKey("minecraft:iron_boots");
        final var sword = new ItemKey("minecraft:stone_sword");
        final var day = VillagerResidentViews.view(this.world, 11, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final var night = VillagerResidentViews.view(this.world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final var carpenter = VillagerResidentViews.view(this.world, 13, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        for (var guard : List.of(day, night)) {
            this.core.inventory.carry(guard.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        }
        this.core.inventory.carry(carpenter.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(carpenter.actorId(), boots.value(), 1);
        this.core.inventory.carry(carpenter.actorId(), sword.value(), 1);
        final var all = VillagerResidentViews.capture(1L, day, night, carpenter);
        this.lists.tick(1L, all);

        // Each guard needs a sword and wants boots. Made for nobody, the boots are no hand-over: a want is bought or fetched.
        this.core.inventory.carry(day.actorId(), "minecraft:wooden_sword", 1);
        this.core.inventory.carry(night.actorId(), "minecraft:wooden_sword", 1);
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, all);
        long tick = 1L + VillagerWishlists.REFRESH_TICKS;
        for (int pass = 0; pass < 4; pass++) {
            this.gifts.tick(tick += 120L, all, Set.of(), Set.of());
        }
        assertTrue(this.exchanges.isEmpty(), "armour nobody ordered for a guard is not handed over: " + this.exchanges);

        // Made for the night guard: no pass hands it to the day guard, and the night guard is handed it.
        this.gifts.madeFor((giver, receiver, item) -> giver.equals(carpenter.actorId())
            && receiver.equals(night.actorId()) && item.equals(boots));
        this.gifts.madeForAnother((giver, receiver, item) -> giver.equals(carpenter.actorId())
            && !receiver.equals(night.actorId()) && (item.equals(boots) || item.equals(sword)));
        final var withoutNight = VillagerResidentViews.capture(1L, day, carpenter);
        for (int pass = 0; pass < 4; pass++) {
            this.gifts.tick(tick += 120L, withoutNight, Set.of(), Set.of());
        }
        assertTrue(this.exchanges.isEmpty(), "the day guard is handed nothing made for the night guard: " + this.exchanges);
        for (int pass = 0; pass < 4 && this.exchanges.isEmpty(); pass++) {
            this.gifts.tick(tick += 120L, all, Set.of(), Set.of());
        }
        assertEquals(1, this.exchanges.size());
        assertEquals(List.of(new ExchangeLine(boots, 1)), this.exchanges.getFirst().firstToSecond());
        assertEquals(carpenter.actorId().toString(), this.exchanges.getFirst().first().stableId());
        assertEquals(night.actorId().toString(), this.exchanges.getFirst().second().stableId());
    }

    @Test
    void aSwordMadeForOneGuardIsNotHandedToAnotherThatNeedsOne() {
        // The village's first sword goes to the guard it was made for, not to whichever guard's turn comes first.
        final var sword = new ItemKey("minecraft:stone_sword");
        final var day = VillagerResidentViews.view(this.world, 11, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final var night = VillagerResidentViews.view(this.world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final var carpenter = VillagerResidentViews.view(this.world, 13, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        for (var resident : List.of(day, night, carpenter)) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        }
        this.core.inventory.carry(carpenter.actorId(), sword.value(), 1);
        this.gifts.madeFor((giver, receiver, item) -> giver.equals(carpenter.actorId())
            && receiver.equals(night.actorId()) && item.equals(sword));
        this.gifts.madeForAnother((giver, receiver, item) -> giver.equals(carpenter.actorId())
            && !receiver.equals(night.actorId()) && item.equals(sword));
        final var withoutNight = VillagerResidentViews.capture(1L, day, carpenter);
        this.lists.tick(1L, VillagerResidentViews.capture(1L, day, night, carpenter));
        long tick = 1L;
        for (int pass = 0; pass < 4; pass++) {
            this.gifts.tick(tick += 120L, withoutNight, Set.of(), Set.of());
        }
        assertTrue(this.exchanges.isEmpty(), "the day guard's need does not take the night guard's sword: " + this.exchanges);
        final var all = VillagerResidentViews.capture(1L, day, night, carpenter);
        for (int pass = 0; pass < 4 && this.exchanges.isEmpty(); pass++) {
            this.gifts.tick(tick += 120L, all, Set.of(), Set.of());
        }
        assertEquals(night.actorId().toString(), this.exchanges.getFirst().second().stableId());
        assertEquals(List.of(new ExchangeLine(sword, 1)), this.exchanges.getFirst().firstToSecond());
    }

    @Test
    void anIncomingMaterialHandoverHoldsTheReceiverOutOfACompetingChestTrip() {
        final var log = new ItemKey("minecraft:spruce_log");
        this.materialWishes.put(this.hungry.actorId(), List.of(new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(log), 1, 0, "material for an order")));
        this.core.inventory.carry(this.farmer.actorId(), log.value(), 8);
        final var capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        final var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new org.bukkit.Location(world, x, y, z));
        catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 1L);
        final var store = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), catalog,
            (world, x, y, z) -> Map.of(log, 1), this.lists::wishes, this.released::add, Logger.getLogger("test"));

        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        assertEquals(Set.of(this.hungry.actorId(), this.farmer.actorId()), this.gifts.activeActorIds());
        store.tick(2L, capture, Set.of(), this.gifts.activeActorIds());
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.gifts.stop();
        store.tick(2L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), this.gifts.activeActorIds());
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(this.hungry.actorId(), this.core.inventory.transfers.getFirst().actorId());
        assertEquals(log, this.core.inventory.transfers.getFirst().item());
    }

    @Test
    void stockedSwordReachesTheOrdinaryHandOverOnlyAfterWithdrawalAndWake() {
        var guard = VillagerResidentViews.view(this.world, 11, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        var initial = VillagerResidentViews.capture(1L, guard, this.farmer);
        var sword = new ItemKey("minecraft:wooden_sword");
        var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new org.bukkit.Location(world, x, y, z));
        catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 1L);
        var store = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), catalog,
            (world, x, y, z) -> Map.of(sword, 1), this.lists::wishes, this.released::add, Logger.getLogger("test"));
        store.supplyShelteredGuards(() -> Set.of(guard.actorId()));
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 4);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", 4);
        this.lists.tick(1L, initial);
        store.tick(1L, initial, Set.of(), Set.of());
        this.gifts.tick(1L, initial, Set.of(), store.activeActorIds());
        assertTrue(this.exchanges.isEmpty());
        this.core.inventory.completeTransfer();
        store.tick(2L, initial, Set.of(), Set.of());
        this.gifts.tick(41L, initial, Set.of(), store.activeActorIds());
        assertTrue(this.exchanges.isEmpty(), "the ordinary hand-over respects shelter");
        assertEquals(1, this.core.inventory.count(this.farmer.actorId(), sword.value()));
        var awake = VillagerResidentViews.withPhase(guard, VillagerDailyPhase.ACTIVE, true);
        this.gifts.tick(121L, VillagerResidentViews.capture(121L, awake, this.farmer), Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        var actual = this.exchanges.getFirst();
        assertEquals(this.farmer.actorId().toString(), actual.first().stableId());
        assertEquals(guard.actorId().toString(), actual.second().stableId());
        assertEquals(List.of(new ExchangeLine(sword, 1)), actual.firstToSecond());
        assertTrue(actual.secondToFirst().isEmpty());
    }

    @Test
    void aCraftedGateIsOfferedWhenTheRequestingFarmerFinishesOtherWork() {
        var gate = new ItemKey("minecraft:oak_fence_gate");
        this.core.inventory.carry(this.hungry.actorId(), gate.value(), 1);
        this.materialWishes.put(this.farmer.actorId(), List.of(new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(gate), 1, 0,
            "a farmer needs real fence and gate materials for its village's animal pen")));
        var capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);

        this.gifts.tick(1L, capture, Set.of(), Set.of(this.farmer.actorId()));
        assertTrue(this.exchanges.isEmpty());

        var plotEnded = Set.of(this.farmer.actorId());
        this.gifts.tick(10L, capture, Set.of(), Set.of(this.farmer.actorId()), plotEnded,
            actor -> this.materialWishes.getOrDefault(actor, List.of()));
        assertTrue(this.exchanges.isEmpty(), "a different current owner still holds the farmer");
        this.gifts.tick(11L, capture, Set.of(), Set.of(), plotEnded,
            actor -> this.materialWishes.getOrDefault(actor, List.of()));
        assertEquals(1, this.exchanges.size(), "the pen handover runs before the next ordinary gift turn");
        var offer = this.exchanges.getFirst();
        assertEquals(this.hungry.actorId().toString(), offer.first().stableId());
        assertEquals(this.farmer.actorId().toString(), offer.second().stableId());
        assertEquals(List.of(new ExchangeLine(gate, 1)), offer.firstToSecond());
        assertTrue(offer.secondToFirst().isEmpty());
    }

    @Test
    void aFarmerWalksToAnExistingMeetingStandForAnOutOfRangeGate() {
        var gate = new ItemKey("minecraft:oak_fence_gate");
        this.core.inventory.carry(this.hungry.actorId(), gate.value(), 1);
        this.materialWishes.put(this.farmer.actorId(), List.of(new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(gate), 1, 0, "pen gate")));
        var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new org.bukkit.Location(world, x, y, z));
        catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 30, 64, 0)), 1);
        this.gifts.penRendezvous(this.core.navigation, catalog);
        var far = new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(), this.farmer.world(),
            this.world.location(90, 64, 0), this.farmer.phase(), false, this.farmer.villageKey(), this.farmer.villageCenter());
        var capture = VillagerResidentViews.capture(1, this.hungry, far);
        this.lists.tick(1, capture);
        this.gifts.tick(1, capture, Set.of(), Set.of(), Set.of(),
            actor -> this.materialWishes.getOrDefault(actor, List.of()));
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(far.actorId(), this.core.navigation.submissions.getFirst().actorId());
        assertEquals(30.0, this.core.navigation.submissions.getFirst().target().x());
        assertEquals(Set.of(far.actorId()), this.gifts.activeActorIds());
        assertTrue(this.exchanges.isEmpty());

        this.core.navigation.arrive(this.core.navigation.requestsFor(far.actorId()).getFirst());
        this.gifts.tick(11, VillagerResidentViews.capture(11, this.hungry, this.farmer), Set.of(), Set.of(),
            Set.of(), actor -> this.materialWishes.getOrDefault(actor, List.of()));
        assertEquals(List.of(new ExchangeLine(gate, 1)), this.exchanges.getFirst().firstToSecond());
    }

    @Test
    void aStingyNeighbourSharesNothingAndAGenerousOneSharesFoodDownToItsNeed() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.generosity.put(this.farmer.actorId(), 0.0D);

        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty());
        assertEquals(0, ai.epic.villagers.role.VillagerDispositionEffects.neighbourShare(16, true, 20, 0.0D));
        assertEquals(8, ai.epic.villagers.role.VillagerDispositionEffects.neighbourShare(16, true, 20, 0.25D));
        assertEquals(4, ai.epic.villagers.role.VillagerDispositionEffects.neighbourShare(4, true, 20, 0.5D));
        assertEquals(16, ai.epic.villagers.role.VillagerDispositionEffects.neighbourShare(4, true, 20, 1.0D));
        assertEquals(1, ai.epic.villagers.role.VillagerDispositionEffects.neighbourShare(1, false, 20, 1.0D));
    }

    @Test
    void doorPlanksAreHandedOverButLogsAndDirtAreNot() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 16);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 16);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 4);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_log", 6);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:dirt", 6);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "logs and dirt for a door are goods to trade, not gifts");

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:spruce_planks", 4);
        this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        assertEquals("minecraft:spruce_planks", this.exchanges.getLast().firstToSecond().getFirst().item().value());
        assertEquals(2, this.exchanges.getLast().firstToSecond().getFirst().amount());
    }

    @Test
    void nobodyIsWalkedDownASlopeToHandSomethingOver() {
        // Live 2026-11-13: Amara was walked forty-four blocks down to a neighbour at the dirt pit, and shot there.
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        final org.bukkit.Location below = this.hungry.position().clone().subtract(0.0D, 44.0D, 0.0D);
        final VillagerResidentView downTheSlope = new VillagerResidentView(this.hungry.resident(), this.hungry.snapshot(), this.hungry.world(),
            below, this.hungry.phase(), this.hungry.onDuty(), this.hungry.villageKey(), this.hungry.villageCenter());
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, downTheSlope, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "the hand-over waits until both are home");
    }

    @Test
    void armedGuardOffersItsNewLoafToItsFoodlessNeighbour() {
        final VillagerResidentView maker = VillagerResidentViews.view(
            this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final VillagerResidentView receiver = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        this.core.inventory.carry(maker.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(receiver.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(maker.actorId(), "minecraft:sweet_berries", VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(maker.actorId(), "minecraft:bread", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, maker, receiver);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());

        assertEquals(1, this.exchanges.size());
        final ExchangeRequest gift = this.exchanges.getFirst();
        assertEquals(maker.actorId().toString(), gift.first().stableId());
        assertEquals(receiver.actorId().toString(), gift.second().stableId());
        assertEquals(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 1)), gift.firstToSecond());
        assertTrue(gift.secondToFirst().isEmpty());
    }

    @Test
    void aStandInsFirstLoafGoesToTheFarmerItStandsInFor() {
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 12, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        // One loaf, which a shepherd would keep for itself, and a stingy nature besides.
        this.core.inventory.carry(shepherd.actorId(), "minecraft:bread", 1);
        this.generosity.put(shepherd.actorId(), 0.0D);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, shepherd, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "its one loaf is its own");

        this.gifts.feedFirst(Map.of(shepherd.actorId(), Set.of(this.farmer.actorId())));
        this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        final ExchangeRequest gift = this.exchanges.getLast();
        assertEquals(shepherd.actorId().toString(), gift.first().stableId());
        assertEquals(this.farmer.actorId().toString(), gift.second().stableId(), "the farmer before the hungry baker, whose turn came first");
        assertEquals(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 1)), gift.firstToSecond());
    }

    @Test
    void nobodyIsWalkedOntoAFieldToHandSomethingOver() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.keepOffFields(view -> view.actorId().equals(this.hungry.actorId()), actorId -> false);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "the receiver stands on a field: the giver would tread the crops");
        // Starving or at the edge, its food is never held for a field.
        this.gifts.keepOffFields(view -> view.actorId().equals(this.hungry.actorId()), actorId -> actorId.equals(this.hungry.actorId()));
        this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size(), "a life comes before a crop cell");
        assertEquals(new ItemKey("minecraft:bread"), this.exchanges.getLast().firstToSecond().getFirst().item());
    }

    @Test
    void oneOnAHungerBreakIsHandedAnyNeedAndGivesOnlyBesideItsNeighbour() {
        // Minds, as director, 2026-11-14: Sandwall's crafter Raymond, on a hunger break, could not be handed the log of
        // its miner's pickaxe; a hand-over costs the one standing still nothing, and one inside a house costs no walk.
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:wooden_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.foodOnlyFor(actorId -> actorId.equals(this.farmer.actorId()));
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size(), "the farmer on a break, short of the edge, is handed its hoe");
        assertEquals(new ItemKey("minecraft:wooden_hoe"), this.exchanges.getLast().firstToSecond().getFirst().item());

        // A giver on a break four blocks off walks to nobody; one already beside its neighbour hands it over.
        final VillagerGiftsTest other = new VillagerGiftsTest();
        final VillagerResidentView beside = VillagerResidentViews.view(
            other.world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView far = VillagerResidentViews.view(
            other.world, 16, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView near = VillagerResidentViews.view(
            other.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        for (VillagerResidentView view : List.of(beside, far, near)) {
            other.core.inventory.carry(view.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        }
        other.core.inventory.carry(beside.actorId(), "minecraft:wooden_hoe", 1);
        other.gifts.foodOnlyFor(actorId -> actorId.equals(beside.actorId()));
        final VillagerResidentCapture farOnly = VillagerResidentViews.capture(1L, beside, far);
        other.lists.tick(1L, farOnly);
        other.gifts.tick(1L, farOnly, Set.of(), Set.of());
        assertTrue(other.exchanges.isEmpty(), "four blocks off, a giver on a break walks to nobody");
        final VillagerGiftsTest house = new VillagerGiftsTest();
        for (VillagerResidentView view : List.of(beside, near)) {
            house.core.inventory.carry(view.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        }
        house.core.inventory.carry(beside.actorId(), "minecraft:wooden_hoe", 1);
        house.gifts.foodOnlyFor(actorId -> actorId.equals(beside.actorId()));
        final VillagerResidentCapture nearBy = VillagerResidentViews.capture(1L, beside, near);
        house.lists.tick(1L, nearBy);
        house.gifts.tick(1L, nearBy, Set.of(), Set.of());
        assertEquals(1, house.exchanges.size(), "two blocks off, inside one house, it hands the hoe over");
        assertEquals(near.actorId().toString(), house.exchanges.getLast().second().stableId());
    }

    @Test
    void oneAtTheEdgeGivesNothingAndIsHandedOnlyFood() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        // The one with food to give is at the edge itself: it walks to nobody.
        this.gifts.foodOnlyFor(actorId -> actorId.equals(this.farmer.actorId()));
        this.gifts.foodWorkFor(actorId -> true, (actorId, wish) -> false);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty());
        // The receiver at the edge is handed its food.
        this.gifts.foodOnlyFor(actorId -> actorId.equals(this.hungry.actorId()));
        this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        assertEquals(new ItemKey("minecraft:bread"), this.exchanges.getLast().firstToSecond().getFirst().item());
    }

    @Test
    void shortOfTheEdgeOneOnAHungerBreakIsHandedItsFoodWorkAndMayHandItOver() {
        // Minds' scout, 2026-11-13: in Fallowmere, every resident starving, Warren's bread waited all night on a wheat Alice carried.
        final int food = VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:wooden_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        final java.util.Set<ActorId> edge = new java.util.HashSet<>(Set.of(this.farmer.actorId()));
        this.gifts.foodOnlyFor(actorId -> true);
        this.gifts.foodWorkFor(edge::contains, (actorId, wish) -> VillagerCraftingRules.hoe(wish));

        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "the farmer at the edge is handed food and nothing else");
        edge.clear();
        edge.add(this.hungry.actorId());
        this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "the giver at the edge gives nothing");
        edge.clear();
        this.gifts.tick(1L + 2L * VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size(), "both starving, short of the edge: the hoe reaches the farmer");
        assertEquals(new ItemKey("minecraft:wooden_hoe"), this.exchanges.getLast().firstToSecond().getFirst().item());
    }

    @Test
    void aHungryGiverWalksForBreadWheatButNotAnUnrelatedMaterial() {
        final ItemKey wheat = new ItemKey("minecraft:wheat");
        final ItemKey log = new ItemKey("minecraft:oak_log");
        final var breadBill = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(wheat), 3, 2, "a crafter needs wheat to make minecraft:bread");
        final var unrelated = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(log), 1, 0, "a crafter needs logs for a fence");
        final var donor = VillagerResidentViews.view(this.world, 18, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(donor.actorId(), wheat.value(), 1);
        this.core.inventory.carry(donor.actorId(), log.value(), 32);
        for (var resident : List.of(donor, this.hungry)) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_WANTED);
        }
        assertTrue(donor.position().distance(this.hungry.position()) > VillagerGifts.NO_WALK_BLOCKS);
        this.materialWishes.put(this.hungry.actorId(), List.of(unrelated, breadBill));
        final var capture = VillagerResidentViews.capture(1L, this.hungry, donor);
        this.lists.tick(1L, capture);
        this.gifts.foodOnlyFor(actorId -> true);
        this.gifts.foodWorkFor(actorId -> false, (actorId, wish) -> actorId.equals(this.hungry.actorId())
            && wish.equals(breadBill));

        this.gifts.tick(1L, capture, Set.of(), Set.of());

        assertEquals(1, this.exchanges.size());
        final var gift = this.exchanges.getFirst();
        assertEquals(donor.actorId().toString(), gift.first().stableId());
        assertEquals(this.hungry.actorId().toString(), gift.second().stableId());
        assertEquals(List.of(new ExchangeLine(wheat, 1)), gift.firstToSecond());
        assertTrue(gift.firstApproaches());
    }

    @Test
    void aGiverStandingOnAFieldOnlyWalksOffIt() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.keepOffFields(view -> view.actorId().equals(this.farmer.actorId()), actorId -> false);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
    }

    @Test
    void handoverUsesCurrentHoldsAndGoodsOnItsRoundAndPollsAlarmOnTheNextPass() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        var capture = VillagerResidentViews.capture(139L, this.hungry, this.farmer);
        this.lists.tick(139L, capture);
        this.gifts.workRound.anchor(139L);
        this.gifts.tick(139L, capture, Set.of(), Set.of(this.farmer.actorId()));
        this.gifts.tick(179L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "an intervening free pass cannot start a second turn");
        this.gifts.tick(199L, capture, Set.of(), Set.of(this.farmer.actorId()));
        assertTrue(this.exchanges.isEmpty(), "current work owns the prospective giver");
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 0);
        this.gifts.tick(239L, capture, Set.of(), Set.of());
        assertTrue(this.exchanges.isEmpty(), "the free giver no longer carries those loaves");
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.gifts.tick(279L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        var gift = this.exchanges.getFirst();
        assertEquals(this.farmer.actorId().toString(), gift.first().stableId());
        assertEquals(this.hungry.actorId().toString(), gift.second().stableId());
        assertEquals(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 3)), gift.firstToSecond());
        this.gifts.tick(289L, capture, Set.of(this.hungry.villageKey()), Set.of());
        assertEquals(List.of(gift.requestId()), this.cancelled);
        assertTrue(this.gifts.activeActorIds().isEmpty());
    }

    @Test
    void aNeighbourWithFoodToSpareHandsOverWhatTheHungryResidentMisses() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        final List<List<ai.epic.core.api.actor.ActorId>> handedOver = new java.util.ArrayList<>();
        this.gifts.onHandedOver((giver, receiver) -> handedOver.add(List.of(giver, receiver)));

        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());
        final ExchangeRequest gift = this.exchanges.getLast();
        assertEquals(this.farmer.actorId().toString(), gift.first().stableId());
        assertEquals(this.hungry.actorId().toString(), gift.second().stableId());
        assertEquals(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 3)), gift.firstToSecond());
        assertTrue(gift.secondToFirst().isEmpty());
        assertTrue(gift.firstApproaches());
        assertEquals(List.of(this.farmer.actorId(), this.hungry.actorId()), this.released, "both stand still for it");
        assertEquals(Set.of(this.farmer.actorId(), this.hungry.actorId()), this.gifts.activeActorIds());

        this.core.events.publish(CoreEventKind.EXCHANGE, this.farmer.actorId(), gift.requestId().value().toString(), "exchange_completed");
        this.gifts.tick(2L, capture, Set.of(), Set.of());
        assertTrue(this.gifts.activeActorIds().isEmpty());
        assertEquals(List.of(List.of(this.farmer.actorId(), this.hungry.actorId())), handedOver, "the pair may stop and talk");
    }

    @Test
    void aHoldCancelsAnApproachingHandOverButLetsACommittingOneFinish() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());

        this.cancelOutcome = ai.epic.core.api.ApiOutcome.CONFLICT;
        assertTrue(!this.gifts.preempt(this.farmer.actorId(), 2L));
        assertEquals(Set.of(this.hungry.actorId(), this.farmer.actorId()), this.gifts.activeActorIds());

        this.cancelOutcome = ai.epic.core.api.ApiOutcome.NOT_FOUND;
        assertTrue(this.gifts.preempt(this.farmer.actorId(), 3L));
        assertTrue(this.gifts.activeActorIds().isEmpty());
        assertTrue(!this.gifts.preempt(this.farmer.actorId(), 4L));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aCommittingHandOverSurvivesAnAlarmOrDeadline(boolean alarm) {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        final var capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        final var original = this.exchanges.getFirst();
        this.cancelOutcome = ai.epic.core.api.ApiOutcome.CONFLICT;
        final var alarmed = alarm ? Set.of(this.hungry.villageKey()) : Set.<String>of();
        final long stoppedAt = alarm ? 2L : 1L + VillagerGifts.EXCHANGE_TIMEOUT_TICKS;

        this.gifts.tick(stoppedAt, capture, alarmed, Set.of());

        assertEquals(List.of(original.requestId()), this.cancelled);
        assertEquals(Set.of(this.hungry.actorId(), this.farmer.actorId()), this.gifts.activeActorIds());
        assertEquals(List.of(original), this.exchanges);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.farmer.actorId(),
            original.requestId().value().toString(), "exchange_completed");
        this.gifts.tick(stoppedAt + 1, capture, alarmed, Set.of());
        assertTrue(this.gifts.activeActorIds().isEmpty());
        assertEquals(List.of(original), this.exchanges);
    }

    @Test
    void anAlarmCancelsTheHandOverUnderWay() {
        this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 20);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
        this.lists.tick(1L, capture);
        this.gifts.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.exchanges.size());

        final List<ai.epic.core.api.actor.ActorId> handedOver = new java.util.ArrayList<>();
        this.gifts.onHandedOver((giver, receiver) -> handedOver.add(giver));
        this.gifts.tick(2L, capture, Set.of(this.hungry.villageKey()), Set.of());

        assertEquals(List.of(this.exchanges.getLast().requestId()), this.cancelled);
        assertTrue(handedOver.isEmpty(), "a cancelled hand-over is no occasion to talk");
        assertTrue(this.gifts.activeActorIds().isEmpty());
    }

    @Test
    void aNeighbourWithNoFoodIsFedFromAboveTheGiversOwnNeed() {
        final VillagerResidentView miner = VillagerResidentViews.view(
            this.world, 16, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(miner.actorId(), "minecraft:bread", 8);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, miner);
        this.lists.tick(1L, capture);

        this.gifts.tick(1L, capture, Set.of(), Set.of());

        assertEquals(1, this.exchanges.size(), "a miner keeps 16 food for itself, but not from a starving neighbour");
        assertEquals(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 4)), this.exchanges.getLast().firstToSecond());
    }

    @Test
    void aFirstNeedMayHaveTheBarricadeStockDownToOneBlock() {
        // Minds, 2026-11-14, as director: Sandwall's pickaxe waited on one log while its wood lay in pockets as barricade stock.
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        assertEquals(0, VillagerNeedsPolicy.spare("farmer", Map.of(birch, 2), birch), "two blocks shut its door");
        assertEquals(1, VillagerNeedsPolicy.spare("farmer", Map.of(birch, 2), birch, VillagerGifts.BARRICADE_KEPT_FOR_A_FIRST_NEED),
            "for a first need it keeps one");
        assertEquals(0, VillagerNeedsPolicy.spare("farmer", Map.of(birch, 1), birch, VillagerGifts.BARRICADE_KEPT_FOR_A_FIRST_NEED),
            "and never its last");
    }

    @Test
    void aNeedForFoodThatFindsNoGiverSaysWhyOnce() {
        // Live 2026-11-15, 09:14-09:44: 775's three guards carried no food for half an hour beside a baker with twelve loaves
        // to spare, and no line said why no hand-over started.
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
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
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            this.core.inventory.carry(this.farmer.actorId(), "minecraft:bread", 12);
            final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
            this.lists.tick(1L, capture);
            this.gifts.tick(1L, capture, Set.of(), Set.of(this.farmer.actorId()));
            this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of(this.farmer.actorId()));
            assertTrue(this.exchanges.isEmpty(), "the farmer with bread to spare is driven by other work");
            assertEquals(1, said.stream().filter(line -> line.startsWith(this.hungry.resident().identityName()
                + "'s need for food finds no giver: 0 neighbours awake and free")).count(), "said once: " + said);
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aFirstNeedThatFindsNoGiverSaysWhyOnce() {
        // villagers-scout, 2026-11-14: Sandwall's pickaxe order was dropped three times with no line saying why.
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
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
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            this.core.inventory.carry(this.hungry.actorId(), "minecraft:bread", 1);
            final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.hungry, this.farmer);
            this.lists.tick(1L, capture);
            this.gifts.firstNeeds((actorId, wish) -> actorId.equals(this.hungry.actorId()));
            this.gifts.foodOnlyFor(actorId -> actorId.equals(this.hungry.actorId()));
            this.gifts.foodWorkFor(actorId -> actorId.equals(this.hungry.actorId()), (actorId, wish) -> false);
            this.gifts.tick(1L, capture, Set.of(), Set.of());
            this.gifts.tick(1L + VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
            assertTrue(this.exchanges.isEmpty());
            assertEquals(1, said.stream().filter(line -> line.contains("finds no giver: it is at the edge of starving")).count(),
                "said once while it stays the same: " + said);
            // Short of the edge the neighbours are counted; counts that change as they walk about are not said again.
            this.gifts.foodWorkFor(actorId -> false, (actorId, wish) -> false);
            this.gifts.tick(1L + 2L * VillagerGifts.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
            final VillagerResidentCapture moved = VillagerResidentViews.capture(1L, this.hungry);
            this.gifts.tick(1L + 3L * VillagerGifts.CHECK_PERIOD_TICKS, moved, Set.of(), Set.of());
            assertEquals(1, said.stream().filter(line -> line.startsWith(this.hungry.resident().identityName())
                && line.contains("neighbours awake and free")).count(),
                "said once whatever the counts: " + said);
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void spareKeepsWhatTheRoleWants() {
        assertEquals(4, VillagerNeedsPolicy.spare("miner", Map.of(
            new ItemKey("minecraft:bread"), 10, new ItemKey("minecraft:carrot"), 10), new ItemKey("minecraft:bread")));
        assertEquals(10, VillagerNeedsPolicy.spare("farmer", Map.of(
            new ItemKey("minecraft:bread"), 10, new ItemKey("minecraft:carrot"), 10), new ItemKey("minecraft:bread")),
            "a farmer keeps only the food it needs and gives the rest");
        assertEquals(0, VillagerNeedsPolicy.spare("farmer", Map.of(new ItemKey("minecraft:stone_hoe"), 1), new ItemKey("minecraft:stone_hoe")));
        assertEquals(1, VillagerNeedsPolicy.spare("farmer", Map.of(
            new ItemKey("minecraft:stone_hoe"), 1, new ItemKey("minecraft:iron_hoe"), 1), new ItemKey("minecraft:stone_hoe")));
        assertEquals(1, VillagerNeedsPolicy.spare("farmer", Map.of(new ItemKey("minecraft:stone_pickaxe"), 1), new ItemKey("minecraft:stone_pickaxe")));
        assertEquals(0, VillagerNeedsPolicy.spare("guard", Map.of(new ItemKey("minecraft:iron_sword"), 1), new ItemKey("minecraft:iron_sword")));
    }
}
