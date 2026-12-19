package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.ExchangeStatus;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerDealOutcome;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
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
 * Unit tests for {@link VillagerNeighbourTrades}: a resident with a want walks to the neighbour that
 * spares it, both routes released first; once together they stop in a {@code TRADE} encounter whose
 * record carries the deal, {@code AGREED} while Core's one exchange runs and {@code STRUCK} or
 * {@code FAILED} at its end; a lot the search finds no price for starts no walk and costs no wait, and a pair
 * whose price is gone when they meet gets a final {@code NO_DEAL} and waits; a need is
 * traded only with a stingy seller; a hold ends a walk at once and cancels an exchange unless Core is
 * committing it, the encounter's own holds excepted; and the operator's lever sets up a trade only
 * where the rule finds a price. A buyer whose walk ends apart from a seller that moved on with its work walks once
 * more, and a walk given up or not asked says how it ended and where the two stand. The iron route joins the real
 * traveller and exchange schedulers over the same fake Core inventory and navigation.
 */
final class VillagerNeighbourTradesTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey COBBLE = new ItemKey("minecraft:cobblestone");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 16, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<ExchangeRequest> exchanges = new ArrayList<>();
    private final List<ExchangeRequestId> cancelled = new ArrayList<>();
    private final List<ActorId> released = new ArrayList<>();
    private final List<VillagerDeal> published = new ArrayList<>();
    private final Map<UUID, Map<VillagerDisposition, Double>> traits = new HashMap<>();
    private final Map<ActorId,Integer> sideReads = new HashMap<>();
    private ApiOutcome cancelOutcome = ApiOutcome.NOT_FOUND;
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final Map<ActorId, List<VillagerWish>> craftWishes = new HashMap<>();
    private final VillagerWishlists lists = new VillagerWishlists(this.core.inventory, actorId -> true,
        actorId -> this.craftWishes.getOrDefault(actorId, List.of()));
    private final VillagerResidentEncounters encounters = new VillagerResidentEncounters(
        this.engagements, actorId -> 0.5D, view -> Optional.of(UUID.nameUUIDFromBytes(view.actorId().toString().getBytes())),
        (village, point) -> false, point -> false, () -> 1.0D, Logger.getLogger("test")
    );
    private final TradeService tradeService = new TradeService() {
        @Override
        public ApiResult<ExchangeRequestId> exchange(final ExchangeRequest request) {
            VillagerNeighbourTradesTest.this.exchanges.add(request);
            return ApiResult.accepted(request.requestId());
        }

        @Override
        public ApiResult<ExchangeStatus> status(final ExchangeRequestId requestId) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "exchange_not_found", "fixture");
        }

        @Override
        public ApiResult<ExchangeStatus> cancel(final PluginKey submitter, final ExchangeRequestId requestId) {
            VillagerNeighbourTradesTest.this.cancelled.add(requestId);
            return ApiResult.failure(VillagerNeighbourTradesTest.this.cancelOutcome, "fixture_cancel", "fixture");
        }

        @Override
        public ApiResult<CompletedTradeRecord> completed(final ExchangeRequestId requestId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<List<CompletedTradeRecord>> history(final ActorId actorId, final int maxResults) {
            throw new UnsupportedOperationException();
        }
    };
    private final VillagerNeighbourTrades trades = new VillagerNeighbourTrades(
        this.core.navigation, this.core.outcomes(), this.tradeService, this.core.workOutcomes(),
        this.core.inventory, this.lists::wishes, actorId -> {
            this.sideReads.merge(actorId, 1, Integer::sum);
            return Set.of();
        }, this.released::add,
        identityId -> new VillagerDispositions(identityId, this.traits.getOrDefault(identityId, Map.of()), Optional.empty()),
        VillagerTradeAppraiserTest.appraiser(), this.encounters, this.engagements, Logger.getLogger("test")
    );

    VillagerNeighbourTradesTest() {
        // Ground under the residents: a walk to one goes to its grounded stance (VillagerBodyStance).
        this.world.floor(63, -40, 80);
        this.encounters.onEvents((kind, encounter, reason) -> encounter.deal()
            .filter(deal -> kind == ai.epic.villagers.api.VillagerEncounterEventKind.DEAL).ifPresent(this.published::add));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", 4);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
    }

    @Test
    void aSellerStandingOnAFieldIsNotWalkedTo() {
        this.trades.keepOffFields(view -> view.actorId().equals(this.baker.actorId()));
        this.pass(1L, this.baker, this.miner);
        assertTrue(this.core.navigation.submissions.isEmpty(), "the buyer would tread the crops to reach the seller");
        assertTrue(this.trades.activeActorIds().isEmpty());
    }

    @Test
    void aWantIsBoughtFromTheNeighbourThatSparesItAndStruckWhenTheExchangeCompletes() {
        final VillagerNeighbourTrades.Summary first = this.pass(1L, this.baker, this.miner);
        assertFalse(first.changed());
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getFirst().actorId());
        assertEquals(List.of(this.miner.actorId(), this.baker.actorId()), this.released);
        assertEquals(Set.of(this.baker.actorId(), this.miner.actorId()), this.trades.activeActorIds());
        this.pass(41L, this.baker, this.miner);
        assertTrue(this.encounters.current().isEmpty(), "still walking");

        this.pass(60L, this.baker, this.beside(this.miner));
        assertEquals(1, this.core.navigation.cancelled.size());
        final VillagerEncounter met = this.encounters.current().getFirst();
        assertEquals(VillagerEncounterCause.TRADE, met.cause());
        assertEquals(this.baker.actorId(), met.first().actorId());
        final VillagerDeal agreed = met.deal().orElseThrow();
        assertEquals(VillagerDealOutcome.AGREED, agreed.outcome());
        assertEquals(List.of(new ExchangeLine(BREAD, 12)), agreed.sellerGives());
        assertEquals(List.of(new ExchangeLine(COBBLE, 14)), agreed.buyerGives());
        assertEquals(10, agreed.sellerFloor());
        assertEquals(18, agreed.buyerCeiling());
        assertEquals(3, agreed.rounds());
        assertEquals(this.miner.resident().identityId(), agreed.buyer().identityId());
        final ExchangeRequest exchange = this.exchanges.getFirst();
        assertEquals(this.miner.actorId().toString(), exchange.first().stableId());
        assertEquals(Set.of(this.baker.actorId(), this.miner.actorId()), this.trades.exchangingActorIds());
        assertFalse(this.trades.preempt(this.miner.actorId(), 61L), "the encounter's own hold is no other owner");
        assertEquals(Optional.of(agreed), this.encounters.extend(met.encounterId(), 100, 61L).orElseThrow().deal(),
            "an extension keeps the deal");

        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), exchange.requestId().value().toString(), "exchange_completed");
        final VillagerNeighbourTrades.Summary done = this.pass(70L, this.baker, this.beside(this.miner));
        assertEquals(1, done.struck());
        assertEquals(1, done.struckTotal());
        final VillagerDeal struck = this.encounters.current().getFirst().deal().orElseThrow();
        assertEquals(VillagerDealOutcome.STRUCK, struck.outcome());
        assertEquals("struck", struck.code());
        assertEquals(agreed.dealId(), struck.dealId());
        assertEquals(Optional.of(70L), struck.endedTick());
        assertEquals(List.of(VillagerDealOutcome.AGREED, VillagerDealOutcome.STRUCK), this.published.stream().map(VillagerDeal::outcome).toList());
        assertTrue(this.trades.activeActorIds().isEmpty());

        this.pass(70L + VillagerNeighbourTrades.TRADE_COOLDOWN_TICKS - 200L, this.baker, this.miner);
        assertEquals(1, this.core.navigation.submissions.size(), "both rest ten minutes after a deal");
    }

    @Test
    void theAffordableAlternativeIsTheOnlyGoodSubmittedForSettlement() {
        final ItemKey diamond = new ItemKey("minecraft:diamond");
        this.core.inventory.carry(this.baker.actorId(), diamond.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), COBBLE.value(), 8);
        this.core.inventory.carry(this.miner.actorId(), BREAD.value(), 16);
        this.craftWishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.WANT,
            VillagerWishPurpose.BUILDING, List.of(diamond, BREAD), 4, 0, "an alternative is acceptable")));

        this.pass(1L, this.baker, this.miner);
        this.pass(60L, this.baker, this.beside(this.miner));
        assertEquals(1, this.exchanges.size());
        final ExchangeRequest exchange = this.exchanges.getFirst();
        assertEquals(List.of(BREAD), exchange.secondToFirst().stream().map(ExchangeLine::item).toList());
        assertEquals(List.of(COBBLE), exchange.firstToSecond().stream().map(ExchangeLine::item).toList());

        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(),
            exchange.requestId().value().toString(), "exchange_completed");
        assertEquals(1, this.pass(70L, this.baker, this.beside(this.miner)).struck());
        assertEquals(exchange.secondToFirst(), this.published.getLast().sellerGives());
    }

    @Test
    void aLotTheSearchFindsNoPriceForStartsNoWalkAndCostsNoWait() {
        // Live 2026-11-29 on the test server: nine deals "not struck (price_too_low)", all single-item lots, such as "Oscar wheat x1
        // for Anton's sweet_berries (floor 1, ceiling 0)": both walked, stopped and waited ten minutes for a price the
        // search had already found not to exist. Here the miner misses one loaf and has only emeralds to pay with.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED - 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:emerald", 3);
        final VillagerNeighbourTrades.Summary none = this.pass(1L, this.baker, this.miner);
        assertTrue(this.core.navigation.submissions.isEmpty(), "no walk for a lot without a price");
        assertTrue(this.released.isEmpty(), "and nobody is taken from what it does");
        assertEquals(0, none.refused());
        assertTrue(this.published.isEmpty());

        // Neither waits for it: with cobblestone to pay, the next search starts the trade.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
        this.pass(1L + VillagerNeighbourTrades.CHECK_PERIOD_TICKS, this.baker, this.miner);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getFirst().actorId());
    }

    @Test
    void aPairWhosePriceIsGoneWhenTheyMeetStopsForAFinalNoDealAndWaits() {
        // The search priced the deal in cobblestone; by the meeting the miner has only emeralds left.
        this.pass(1L, this.baker, this.miner);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:emerald", 3);
        final VillagerNeighbourTrades.Summary refused = this.pass(60L, this.baker, this.beside(this.miner));
        assertEquals(1, refused.refused());
        assertTrue(this.exchanges.isEmpty());
        final VillagerDeal deal = this.encounters.current().getFirst().deal().orElseThrow();
        assertEquals(VillagerDealOutcome.NO_DEAL, deal.outcome());
        assertEquals("price_too_low", deal.code());
        assertEquals(1, deal.sellerFloor(), "the baker asked an emerald for a dozen loaves");
        assertEquals(0, deal.buyerCeiling());
        assertTrue(deal.buyerGives().isEmpty());
        assertTrue(this.trades.activeActorIds().isEmpty());

        // With cobblestone again the deal has a price, but the pair's wait stands.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
        this.pass(60L + VillagerNeighbourTrades.TRADE_COOLDOWN_TICKS + 1_000L, this.baker, this.miner);
        assertEquals(1, this.core.navigation.submissions.size(), "the pair waits longer than either alone");
        this.pass(60L + VillagerNeighbourTrades.NO_DEAL_PAIR_TICKS + 200L, this.baker, this.miner);
        assertEquals(2, this.core.navigation.submissions.size());
    }

    @Test
    void anExchangeThatFailsEndsTheDealFailedWithCoresCode() {
        this.pass(1L, this.baker, this.miner);
        this.pass(60L, this.baker, this.beside(this.miner));
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), this.exchanges.getFirst().requestId().value().toString(),
            "exchange_failed_inventory_changed");
        final VillagerNeighbourTrades.Summary done = this.pass(70L, this.baker, this.beside(this.miner));
        assertEquals(1, done.failed());
        final VillagerDeal failed = this.published.getLast();
        assertEquals(VillagerDealOutcome.FAILED, failed.outcome());
        assertEquals("exchange_failed_inventory_changed", failed.code());
    }

    @Test
    void anExchangeCorePausedIsAskedAgainAndTheDealIsStillStruck() {
        this.pass(1L, this.baker, this.miner);
        this.pass(60L, this.baker, this.beside(this.miner));
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), this.exchanges.getFirst().requestId().value().toString(),
            "exchange_failed_approach_refused_planning_paused_for_server_pressure");
        final VillagerNeighbourTrades.Summary waiting = this.pass(70L, this.baker, this.beside(this.miner));
        assertEquals(0, waiting.failed(), "a paused exchange is no failed deal");
        assertEquals(1, this.exchanges.size());

        this.pass(70L + VillagerNeighbourTrades.PAUSED_RETRY_TICKS, this.baker, this.beside(this.miner));
        assertEquals(2, this.exchanges.size(), "the same deal's exchange is asked again");
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), this.exchanges.getLast().requestId().value().toString(),
            "exchange_completed");
        final VillagerNeighbourTrades.Summary done = this.pass(80L + VillagerNeighbourTrades.PAUSED_RETRY_TICKS, this.baker, this.beside(this.miner));
        assertEquals(1, done.struck());
        assertEquals(VillagerDealOutcome.STRUCK, this.published.getLast().outcome());
    }

    @Test
    void aNeedIsTradedOnlyWithAStingySeller() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", 0);
        this.pass(1L, this.baker, this.miner);
        assertTrue(this.core.navigation.submissions.isEmpty(), "a neutral neighbour hands a need over for nothing");
        this.traits.put(this.baker.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        this.pass(1L + VillagerNeighbourTrades.CHECK_PERIOD_TICKS, this.baker, this.miner);
        assertEquals(1, this.core.navigation.submissions.size());
    }

    @Test
    void aHoldEndsAWalkAtOnceAndCancelsAnExchangeUnlessCoreCommitsIt() {
        this.pass(1L, this.baker, this.miner);
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.baker.actorId(), "player_dialogue", 200), 10L);
        assertTrue(this.trades.preempt(this.baker.actorId(), 10L));
        assertEquals(1, this.core.navigation.cancelled.size());
        assertTrue(this.trades.activeActorIds().isEmpty());
        this.engagements.clear();

        this.pass(10L + VillagerNeighbourTrades.AFTER_WALK_TICKS + VillagerNeighbourTrades.CHECK_PERIOD_TICKS, this.baker, this.miner);
        final long together = 2_000L;
        this.pass(together, this.baker, this.beside(this.miner));
        assertEquals(1, this.exchanges.size());
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.miner.actorId(), "player_dialogue", 200), together + 1L);
        this.cancelOutcome = ApiOutcome.CONFLICT;
        assertFalse(this.trades.preempt(this.miner.actorId(), together + 1L), "Core is committing it");
        assertEquals(VillagerDealOutcome.AGREED, this.published.getLast().outcome());
        this.cancelOutcome = ApiOutcome.NOT_FOUND;
        assertTrue(this.trades.preempt(this.miner.actorId(), together + 2L));
        assertEquals(VillagerDealOutcome.FAILED, this.published.getLast().outcome());
        assertEquals("cancelled", this.published.getLast().code());
        assertTrue(this.trades.activeActorIds().isEmpty());
    }

    @Test
    void theOperatorsLeverSetsUpATradeOnlyWhereTheRuleFindsAPrice() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final String set = this.trades.tradeNear(this.world.location(12.0D, 64.0D, 0.5D), 1L, capture, Set.of(), Set.of(), Set.of());
        assertTrue(set.startsWith("Trade set up: Resident16 walks to Resident10"), set);
        assertEquals(1, this.core.navigation.submissions.size());
        assertTrue(this.trades.tradeNear(this.world.location(12.0D, 64.0D, 0.5D), 2L, capture, Set.of(), Set.of(), Set.of())
            .startsWith("No trade"), "one trade per village at a time");
    }

    @Test
    void theLeverSaysWhatStarvesATradeAndStagingGivesAPairWhatItNeeds() {
        for (VillagerResidentView view : List.of(this.baker, this.miner)) {
            for (ItemKey item : Set.copyOf(this.core.inventory.counts.getOrDefault(view.actorId(), Map.of()).keySet())) {
                this.core.inventory.carry(view.actorId(), item.value(), 0);
            }
        }
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final org.bukkit.Location at = this.world.location(12.0D, 64.0D, 0.5D);
        final String none = this.trades.tradeNear(at, 1L, capture, Set.of(), Set.of(), Set.of());
        assertEquals("No trade: 2 free residents within 24 blocks (0 more at work and not at a safe point), 2 with a wish; of their buyer and seller pairs, "
            + "0 have a seller with a spare the wish accepts, 0 of those a buyer with something to pay, 0 of those a price.", none);

        final String staged = this.trades.tradeStage(at, capture, Set.of(), Set.of(), Set.of(), (actorId, item, amount) -> {
            this.core.inventory.carry(actorId, item.value(), Math.max(amount, this.core.inventory.count(actorId, item.value())));
            return Optional.empty();
        });
        assertTrue(staged.startsWith("Staged: "), staged);
        assertTrue(this.core.navigation.submissions.isEmpty(), "staging starts nothing");
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, capture);
        final String set = this.trades.tradeNear(at, 2L + VillagerWishlists.REFRESH_TICKS, capture, Set.of(), Set.of(), Set.of());
        assertTrue(set.startsWith("Trade set up: "), set);
        assertTrue(this.trades.tradeStage(at, capture, Set.of(), Set.of(), Set.of(this.baker.actorId(), this.miner.actorId()),
            (actorId, item, amount) -> Optional.empty()).startsWith("Nothing staged: of 0 free residents"));
    }

    @Test
    void aWorkerIsTakenFromItsWorkOnlyForAPricedDealAndTheSellerOnlyOnceTheBuyerIsNear() {
        final List<String> left = new ArrayList<>();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        // The miner (buyer, bed x 16) and the baker (seller, bed x 10) are both at field work, six blocks apart.
        final VillagerInterruptibleWork work = new VillagerInterruptibleWork(
            Set.of(this.baker.actorId(), this.miner.actorId()), Set.of(), (actorId, tick) -> left.add(actorId.toString()));
        this.trades.tick(1L, capture, Set.of(), Set.of(), Set.of(), work);
        assertEquals(1, this.core.navigation.submissions.size(), "the deal has a price, so the buyer sets out");
        assertEquals(List.of(this.miner.actorId().toString()), left, "the buyer leaves at once");
        this.trades.tick(2L, VillagerResidentViews.capture(2L, this.baker, this.miner), Set.of(), Set.of(), Set.of(), work);
        assertEquals(List.of(this.miner.actorId().toString(), this.baker.actorId().toString()), left,
            "the seller on the next pass, since the buyer is already within eight blocks");
        assertEquals(Set.of(this.miner.actorId(), this.baker.actorId()), this.trades.activeActorIds());
    }

    @Test
    void aSellerAtAnUnsafePointIsWaitedFor() {
        final List<String> left = new ArrayList<>();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final java.util.concurrent.atomic.AtomicReference<VillagerInterruptibleWork> work = new java.util.concurrent.atomic.AtomicReference<>(
            new VillagerInterruptibleWork(Set.of(this.baker.actorId()), Set.of(), (actorId, tick) -> left.add(actorId.toString())));
        this.trades.tick(1L, capture, Set.of(), Set.of(), Set.of(), work.get());
        assertEquals(1, this.core.navigation.submissions.size());
        // The seller has gone on to collect its drops: not a safe point, so it works on and the buyer waits.
        work.set(new VillagerInterruptibleWork(Set.of(), Set.of(this.baker.actorId()), (actorId, tick) -> left.add(actorId.toString())));
        final VillagerResidentCapture second = VillagerResidentViews.capture(2L, this.baker, this.miner);
        this.trades.tick(2L, second, Set.of(), Set.of(), Set.of(), work.get());
        assertTrue(left.isEmpty());
        assertEquals(Set.of(this.miner.actorId()), this.trades.activeActorIds(), "a working seller is not withheld from its work");
        // Back at field work proper: it is taken now.
        work.set(new VillagerInterruptibleWork(Set.of(this.baker.actorId()), Set.of(), (actorId, tick) -> left.add(actorId.toString())));
        this.trades.tick(3L, VillagerResidentViews.capture(3L, this.baker, this.miner), Set.of(), Set.of(), Set.of(), work.get());
        assertEquals(List.of(this.baker.actorId().toString()), left);
    }

    @Test
    void noTradeNamesWhatKeepsTheResidentsThatAreNotFree() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final String none = this.trades.tradeNear(this.world.location(12.0D, 64.0D, 0.5D), 1L, capture, Set.of(), Set.of(),
            Set.of(this.baker.actorId(), this.miner.actorId()), Map.of(this.baker.actorId(), "berries", this.miner.actorId(), "berries"));
        assertTrue(none.startsWith("No trade: 0 free residents within 24 blocks (0 more at work and not at a safe point), 0 with a wish;"), none);
        assertTrue(none.endsWith(", 2 kept by something else, most often berries (2)."), none);
    }

    @Test
    void aVisitingTraderTradesAsANeighbourOfItsHostVillage() {
        // The baker is a trader from another village, standing in the miner's village under its trip's hold.
        final VillagerResidentView visitor = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(), this.baker.world(),
            this.baker.position(), this.baker.phase(), this.baker.onDuty(), "village-z", this.baker.villageCenter());
        this.engagements.engage(new ai.epic.villagers.api.VillagerEngagementRequest(
            ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, visitor.actorId(), "trading_trip", 6000), 1L);
        this.pass(1L, visitor, this.miner);
        assertTrue(this.core.navigation.submissions.isEmpty(), "residents of two villages do not trade");

        this.trades.visitors(() -> Map.of(visitor.actorId(), this.miner.villageKey()), "trading_trip");
        this.pass(1L + VillagerNeighbourTrades.CHECK_PERIOD_TICKS, visitor, this.miner);
        assertEquals(1, this.core.navigation.submissions.size(), "its own hold does not keep a visitor from a trade");
        assertFalse(this.trades.preempt(visitor.actorId(), 102L), "nor does it end the trade's walk");
        this.pass(160L, visitor, this.beside(this.miner));
        final VillagerDeal agreed = this.encounters.current().getFirst().deal().orElseThrow();
        assertEquals(this.miner.villageKey(), agreed.villageKey(), "the deal is the host village's");
        assertEquals(visitor.resident().identityId(), agreed.seller().identityId());
        assertEquals("encounter", this.engagements.activeFor(visitor.actorId()).orElseThrow().reasonCode(),
            "the trip's hold gave way to the encounter's");

        this.engagements.clear();
        this.engagements.engage(new ai.epic.villagers.api.VillagerEngagementRequest(MINDS, visitor.actorId(), "player_dialogue", 200), 161L);
        assertTrue(this.trades.preempt(visitor.actorId(), 162L) || this.trades.activeActorIds().isEmpty(), "a consumer's hold is another owner");
    }

    @Test
    void aVisitingTraderOffersItsIronToTheResidentWhoNeedsItForASaddle() {
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        final VillagerResidentView visitor = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(),
            this.baker.world(), this.baker.position(), this.baker.phase(), false, "village-z", this.baker.villageCenter());
        this.core.inventory.carry(visitor.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(visitor.actorId(), iron.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.craftWishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "iron ingot for a saddle")));
        this.traits.put(visitor.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        this.engagements.engage(new VillagerEngagementRequest(
            ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, visitor.actorId(), "trading_trip", 6000), 1L);
        this.trades.visitors(() -> Map.of(visitor.actorId(), this.miner.villageKey()), "trading_trip");

        this.pass(1L, visitor, this.miner);
        this.pass(160L, visitor, this.beside(this.miner));
        final var exchange = this.exchanges.getFirst();
        assertEquals(this.miner.actorId().toString(), exchange.first().stableId());
        assertEquals(visitor.actorId().toString(), exchange.second().stableId());
        assertEquals(List.of(new ExchangeLine(iron, 1)), exchange.secondToFirst());
        assertTrue(exchange.firstToSecond().stream().anyMatch(line -> line.item().equals(COBBLE)));
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), exchange.requestId().value().toString(),
            "exchange_completed");
        assertEquals(1, this.pass(170L, visitor, this.beside(this.miner)).struck());
    }

    @Test
    void theLastSourceIngotReachesTheHostTradeThroughTheOriginalVisitorsTrip() {
        final var iron = new ItemKey("minecraft:iron_ingot");
        final var home = "iron-source";
        final var host = this.miner.villageKey();
        final var merchant = VillagerResidentViews.view(
            this.world, 300, "merchant", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var away = new VillagerResidentView(merchant.resident(), merchant.snapshot(), merchant.world(),
            merchant.position(), merchant.phase(), false, home, merchant.position());
        final var arrival = new VillagerResidentView(merchant.resident(), merchant.snapshot(), merchant.world(),
            this.baker.position(), merchant.phase(), false, home, merchant.position());
        this.world.time(1_000L);
        this.core.inventory.carry(merchant.actorId(), iron.value(), 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.craftWishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "iron ingot for a saddle")));
        this.traits.put(merchant.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        final var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new org.bukkit.Location(world, x, y, z));
        catalog.observe(home, this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 302, 64, 0)), 0);
        catalog.observe(host, this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 16, 64, 0)), 0);
        final var trips = new VillagerTravellingTraders(this.core.navigation, this.core.inventory, this.core.workOutcomes(),
            catalog, (world, x, y, z) -> x == 302 ? Map.of(iron, 1) : Map.of(),
            item -> VillagerTraderRule.keeps(item, 64), item -> 1.0D, (held, item) -> 0, this.lists::wishes,
            this.engagements, actor -> actor.equals(merchant.actorId()) ? Optional.of(merchant.resident().identityId()) : Optional.empty(),
            ai.epic.villagers.population.VillagerTraderTripStore.none(), key -> key, Logger.getLogger("test"));
        this.trades.visitors(trips::visitors, "trading_trip");
        final var initialCapture = VillagerResidentViews.capture(1L, away, this.miner);
        this.lists.tick(1L, initialCapture);
        final String sent = trips.send(home, Optional.empty(), 1L, initialCapture, Set.of(), Set.of());
        assertTrue(trips.activeActorIds().contains(merchant.actorId()), sent);
        trips.tick(1L, initialCapture, Set.of(), Set.of(merchant.actorId()), Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        var loading = VillagerResidentViews.capture(11L, away, this.miner);
        this.lists.tick(11L, loading);
        trips.tick(11L, loading, Set.of(), Set.of(), Set.of(), Set.of());
        final var withdrawal = this.core.inventory.transfers.getFirst();
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.WITHDRAW, withdrawal.direction());
        assertEquals(merchant.actorId(), withdrawal.actorId());
        assertEquals(iron, withdrawal.item());
        assertEquals(1, withdrawal.amount());
        final var pending = VillagerResidentViews.capture(16L, away, this.miner);
        trips.tick(16L, pending, Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(trips.visitors().isEmpty());
        assertTrue(this.core.navigation.requestsFor(merchant.actorId()).isEmpty());
        assertEquals(0, this.core.inventory.count(merchant.actorId(), iron.value()));
        assertEquals(1, this.core.inventory.transfers.size());

        this.core.inventory.completeTransfer();
        trips.tick(21L, VillagerResidentViews.capture(21L, away, this.miner), Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(this.core.navigation.requestsFor(merchant.actorId()).isEmpty());
        trips.tick(60L, VillagerResidentViews.capture(60L, away, this.miner), Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(this.core.navigation.requestsFor(merchant.actorId()).isEmpty());
        trips.tick(61L, VillagerResidentViews.capture(61L, away, this.miner), Set.of(),
            Set.of(merchant.actorId()), Set.of(), Set.of());
        assertTrue(this.core.navigation.requestsFor(merchant.actorId()).isEmpty());
        trips.tick(62L, VillagerResidentViews.capture(62L, away, this.miner), Set.of(), Set.of(), Set.of(), Set.of());
        final var road = this.core.navigation.requestsFor(merchant.actorId());
        assertEquals(1, road.size());
        assertEquals(NavigationMode.SIMULATED_TRANSIT, this.core.navigation.submissions.getLast().mode());
        assertTrue(trips.visitors().isEmpty());
        this.core.navigation.arrive(road.getFirst());
        trips.tick(71L, VillagerResidentViews.capture(71L, arrival, this.miner), Set.of(), Set.of(), Set.of(), Set.of());
        assertEquals(Map.of(merchant.actorId(), host), trips.visitors());
        assertEquals(1, this.core.inventory.count(merchant.actorId(), iron.value()));

        this.pass(81L, arrival, this.miner);
        this.pass(200L, arrival, this.beside(this.miner));
        final var exchange = this.exchanges.getFirst();
        assertEquals(this.miner.actorId().toString(), exchange.first().stableId());
        assertEquals(merchant.actorId().toString(), exchange.second().stableId());
        assertEquals(List.of(new ExchangeLine(iron, 1)), exchange.secondToFirst());
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), exchange.requestId().value().toString(),
            "exchange_completed");
        assertEquals(1, this.pass(210L, arrival, this.beside(this.miner)).struck());
    }

    @Test
    void aNeighbourCanBuySaddleIronWhenTheWorkingCrafterCannotAffordTheOffer() {
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        final var visitor = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(),
            this.baker.world(), this.baker.position(), this.baker.phase(), false, "village-z", this.baker.villageCenter());
        final var crafter = VillagerResidentViews.view(this.world, 20, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(visitor.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(visitor.actorId(), iron.value(), 1);
        for (var resident : List.of(this.miner, crafter)) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        }
        this.core.inventory.carry(crafter.actorId(), COBBLE.value(), 1);
        this.craftWishes.put(crafter.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "iron ingot for a saddle")));
        this.traits.put(visitor.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        this.engagements.engage(new VillagerEngagementRequest(
            ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, visitor.actorId(), "trading_trip", 6000), 1L);
        this.trades.visitors(() -> Map.of(visitor.actorId(), this.miner.villageKey()), "trading_trip");
        final var work = new VillagerInterruptibleWork(Set.of(crafter.actorId()), Set.of(), (actor, tick) -> { });
        final var capture = VillagerResidentViews.capture(1L, visitor, this.miner, crafter);
        this.lists.tick(1L, capture);
        this.trades.tick(1L, capture, Set.of(), Set.of(), Set.of(), work);

        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getFirst().actorId());
        this.pass(160L, visitor, this.beside(this.miner), crafter);
        final var barter = this.exchanges.getFirst();
        assertEquals(List.of(new ExchangeLine(iron, 1)), barter.secondToFirst());
        assertTrue(barter.firstToSecond().stream().anyMatch(line -> line.item().equals(COBBLE)));

        // Adopt the fake Core settlement, then let the ordinary handover choose its original beneficiary.
        this.core.inventory.carry(this.miner.actorId(), iron.value(), 1);
        this.core.inventory.carry(visitor.actorId(), iron.value(), 0);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.miner.actorId(), barter.requestId().value().toString(),
            "exchange_completed");
        assertEquals(1, this.pass(170L, visitor, this.beside(this.miner), crafter).struck());
        final var gifts = new VillagerGifts(this.tradeService, this.core.inventory, this.core.workOutcomes(),
            this.lists::wishes, actor -> Set.of(), actor -> { }, actor -> 0.5D, Logger.getLogger("test"));
        final var buyerAfterTrade = this.beside(this.miner);
        assertTrue(buyerAfterTrade.position().distance(crafter.position()) > VillagerGifts.NO_WALK_BLOCKS);
        final var afterTrade = VillagerResidentViews.capture(240L, buyerAfterTrade, crafter);
        this.lists.tick(240L, afterTrade);
        gifts.tick(240L, afterTrade, Set.of(), Set.of());
        assertEquals(2, this.exchanges.size());
        final var handover = this.exchanges.getLast();
        assertEquals(this.miner.actorId().toString(), handover.first().stableId());
        assertEquals(crafter.actorId().toString(), handover.second().stableId());
        assertEquals(List.of(new ExchangeLine(iron, 1)), handover.firstToSecond());
        assertTrue(handover.secondToFirst().isEmpty());
        assertTrue(handover.firstApproaches(), "Core walks the buyer to the original crafter");
    }

    @Test
    void priorRefusalDoesNotBlockAnotherResidentBuyingSaddleIron() {
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        final var visitor = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(),
            this.baker.world(), this.baker.position(), this.baker.phase(), false, "village-z", this.baker.villageCenter());
        final var crafter = VillagerResidentViews.view(this.world, 20, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        // The visitor carries bread too. The iron has no price for the crafter, so it walks for no iron; the bread it wants
        // has one in cobblestone, and that pair's deal is the one refused.
        this.core.inventory.carry(visitor.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(visitor.actorId(), iron.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(crafter.actorId(), "minecraft:bread", 4);
        this.core.inventory.carry(crafter.actorId(), COBBLE.value(), 64);
        this.craftWishes.put(crafter.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "iron ingot for a saddle")));
        this.traits.put(visitor.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        this.trades.visitors(() -> Map.of(visitor.actorId(), this.miner.villageKey()), "trading_trip");

        this.pass(1L, visitor, crafter);
        assertEquals(crafter.actorId(), this.core.navigation.submissions.getFirst().actorId());
        // The price the search found is gone by the meeting: the crafter has only emeralds left.
        this.core.inventory.carry(crafter.actorId(), COBBLE.value(), 0);
        this.core.inventory.carry(crafter.actorId(), "minecraft:emerald", 3);
        assertEquals(1, this.pass(160L, visitor, this.beside(crafter)).refused());
        assertTrue(this.exchanges.isEmpty());
        // Afterwards only the iron is left to trade: the crafter is fed and the visitor's bread is gone.
        this.core.inventory.carry(crafter.actorId(), "minecraft:emerald", 0);
        this.core.inventory.carry(crafter.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(visitor.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(crafter.actorId(), COBBLE.value(), 64);
        final long later = 161L + VillagerNeighbourTrades.TRADE_COOLDOWN_TICKS;
        this.pass(later, visitor, this.miner, crafter);
        assertEquals(2, this.core.navigation.submissions.size());
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getLast().actorId());
        this.pass(later + 160L, visitor, this.beside(this.miner), crafter);
        assertEquals(List.of(new ExchangeLine(iron, 1)), this.exchanges.getFirst().secondToFirst());
    }

    @Test
    void aNeighbourWhoCanPayBuysFromAVisitingTraderWhatAResidentNeedsAndCannotPayFor() {
        // Minds, as director, 2026-11-15: Emma stood five minutes in Sandwall with 44 dirt while its farmer needed 16 and
        // carried nothing she would take, and its carpenter, with 35 logs, did not ask.
        final VillagerResidentView visitor = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(), this.baker.world(),
            this.baker.position(), this.baker.phase(), this.baker.onDuty(), "village-z", this.baker.villageCenter());
        // The miner has all the food it wants; the farmer has none and nothing to pay with.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 20, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", 0);
        this.engagements.engage(new ai.epic.villagers.api.VillagerEngagementRequest(
            ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, visitor.actorId(), "trading_trip", 6000), 1L);
        this.trades.visitors(() -> Map.of(visitor.actorId(), this.miner.villageKey()), "trading_trip");

        this.pass(1L, visitor, this.miner, farmer);
        assertEquals(1, this.core.navigation.submissions.size(), "a walk to the visitor");
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getLast().actorId(),
            "the miner, who carries cobblestone to pay with, buys the food the farmer needs and cannot pay for");
        this.pass(160L, visitor, this.beside(this.miner), farmer);
        final VillagerDeal agreed = this.encounters.current().getFirst().deal().orElseThrow();
        assertEquals(BREAD, agreed.sellerGives().getFirst().item());
        assertEquals(this.miner.resident().identityId(), agreed.buyer().identityId(), "bought by the miner, paid in its goods");
        assertEquals(COBBLE, agreed.buyerGives().getFirst().item());
    }

    @Test
    void oneGoodsSearchObservesEachHomeVillageOnceAndReadsNewHungerNextTime() {
        var minerAway = new VillagerResidentView(this.miner.resident(), this.miner.snapshot(), this.miner.world(),
            this.miner.position(), this.miner.phase(), false, "village-b", this.miner.villageCenter());
        var residents = new ArrayList<>(List.of(this.baker, minerAway));
        for (int x = 20; x <= 24; x += 2) {
            residents.add(VillagerResidentViews.view(this.world, x, "mason", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false));
        }
        this.trades.visitors(() -> Map.of(minerAway.actorId(), "village-a"), "trading_trip");
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        var meals = new VillagerMealBreaks(this.core.state, this.core.inventory);
        java.util.function.Predicate<ActorId> hungry = actor ->
            meals.lowOnFood(actor) || meals.edgeActorIds().contains(actor) || meals.atTheEdgeByFood(actor);
        var results = new HashMap<String, Boolean>();
        var scans = new ArrayList<String>();
        var probed = new ArrayList<ActorId>();
        java.util.function.Predicate<String> villageHungry = home -> {
            scans.add(home);
            boolean found = residents.stream().filter(person -> person.villageKey().equals(home)).anyMatch(person -> {
                probed.add(person.actorId());
                return hungry.test(person.actorId());
            });
            results.put(home, found);
            return found;
        };
        // The original search asked separately for every distinct side it projected.
        residents.forEach(view -> villageHungry.test(view.villageKey()));
        int oldScans = scans.size();
        int oldResidents = probed.size();
        assertEquals(5, oldScans);
        assertEquals(17, oldResidents);
        scans.clear();
        probed.clear();
        var personal = new ArrayList<ActorId>();
        this.trades.hungry(actor -> { personal.add(actor); return hungry.test(actor); }, villageHungry);
        var views = residents.toArray(VillagerResidentView[]::new);
        this.pass(1, views);
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertEquals(5, this.sideReads.size());
        assertEquals(5, personal.size());
        assertEquals(2, scans.size());
        assertEquals(5, probed.size());
        assertEquals(Map.of("village-a", false, "village-b", false), results);
        System.out.printf("neighbour goods sides=%d villageScans=%d/%d residentHungerChecks=%d/%d%n",
            personal.size(), oldScans, scans.size(), oldResidents, probed.size());

        scans.clear();
        probed.clear();
        personal.clear();
        this.core.state.food.put(this.baker.actorId(), 3);
        this.core.state.hungerUnreadable.add(minerAway.actorId());
        this.pass(1 + VillagerNeighbourTrades.CHECK_PERIOD_TICKS, views);
        assertEquals(Map.of("village-a", true, "village-b", false), results);
        assertEquals(2, scans.size());
        assertEquals(2, probed.size(), "one low resident ends the home scan; the visitor's own home is unavailable");
        assertEquals(5, personal.size());
        assertTrue(this.core.navigation.submissions.isEmpty());
    }

    @Test
    void oneVillageSearchReadsEachCandidateOnceAndNewStockIsRejudgedAtTheMeeting() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        var homeChecks = new ArrayList<Boolean>();
        this.trades.hungry(actor -> false, home -> {
            boolean low = this.core.state.food.getOrDefault(this.baker.actorId(), 20) <= 6;
            homeChecks.add(low);
            return low;
        });
        this.pass(1, this.baker, this.miner);
        assertEquals(List.of(false), homeChecks);
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertEquals(Map.of(this.baker.actorId(), 1, this.miner.actorId(), 1), this.sideReads,
            "the same parties are considered as buyers and sellers across unsuccessful wishes");

        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
        long next = 1 + VillagerNeighbourTrades.CHECK_PERIOD_TICKS;
        this.pass(next, this.baker, this.miner);
        assertEquals(List.of(false, false), homeChecks);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(Map.of(this.baker.actorId(), 2, this.miner.actorId(), 2), this.sideReads);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 0);
        this.core.state.food.put(this.baker.actorId(), 3);
        this.pass(next + 10, this.baker, this.beside(this.miner));
        assertTrue(this.exchanges.isEmpty(), "stock lost while walking cannot be sold");
        assertTrue(this.trades.activeActorIds().isEmpty());
        assertEquals(Map.of(this.baker.actorId(), 3, this.miner.actorId(), 3), this.sideReads);
        assertEquals(List.of(false, false, true, true), homeChecks, "each party is rejudged at the real meeting");
    }

    @Test
    void noNeighboursNeedIsBoughtFromAResidentOfTheVillage() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 20, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", 0);
        this.traits.put(this.baker.resident().identityId(), Map.of(VillagerDisposition.GENEROSITY, 0.2D));
        this.pass(1L, this.baker, this.miner, farmer);
        assertTrue(this.core.navigation.submissions.stream().noneMatch(walk -> walk.actorId().equals(this.miner.actorId())),
            "within its village a need is handed over, never bought for a neighbour");
    }

    @Test
    void sixVillagesKeepEverySearchAndSpreadCurrentStockReadsAcrossTheHundredTickRound() {
        int[] roster = {3, 10, 6, 9, 13, 1};
        var residents = new ArrayList<VillagerResidentView>();
        for (int home = 0; home < roster.length; home++) {
            for (int n = 0; n < roster[home]; n++) {
                var view = VillagerResidentViews.view(this.world, 100 + residents.size(), "miner",
                    VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
                residents.add(new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
                    view.phase(), view.onDuty(), "home-" + home, view.villageCenter()));
            }
        }
        var people = residents.toArray(VillagerResidentView[]::new);
        this.pass(1, people);
        assertEquals(42, this.sideReads.size());
        int peak = 0;
        for (long beginning : List.of(101L, 201L)) {
            this.sideReads.clear();
            var perPass = new ArrayList<Integer>();
            for (long tick = beginning; tick < beginning + 100; tick += 10) {
                int before = this.sideReads.values().stream().mapToInt(Integer::intValue).sum();
                this.pass(tick, people);
                perPass.add(this.sideReads.values().stream().mapToInt(Integer::intValue).sum() - before);
            }
            assertEquals(42, this.sideReads.size());
            assertTrue(this.sideReads.values().stream().allMatch(n -> n == 1), "one original side per resident per round");
            assertTrue(this.core.navigation.submissions.isEmpty());
            System.out.println("round=" + beginning + " stockSides=" + perPass);
            peak = Math.max(peak, perPass.stream().mapToInt(Integer::intValue).max().orElseThrow());
        }
        assertTrue(peak <= 13, "one home per host pass with a six-village roster");
    }

    @Test
    void aLaterVillageReadsNewStockAndAnActualHoldAtItsOwnSearch() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        var local = VillagerResidentViews.view(this.world, 70, "miner",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var other = new VillagerResidentView(local.resident(), local.snapshot(), local.world(), local.position(),
            local.phase(), local.onDuty(), "aaa-other-home", local.villageCenter());
        this.pass(1, this.baker, this.miner, other);
        this.pass(101, this.baker, this.miner, other);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
        var held = VillagerResidentViews.capture(151, this.baker, this.miner, other);
        this.lists.tick(151, held);
        this.trades.tick(151, held, Set.of(), Set.of(), Set.of(this.baker.actorId()));
        assertTrue(this.core.navigation.submissions.isEmpty(), "the due home must respect its current busy seller");
        this.pass(201, this.baker, this.miner, other);
        assertTrue(this.core.navigation.submissions.isEmpty(), "the other home cannot start this pair");
        this.pass(251, this.baker, this.miner, other);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(this.miner.actorId(), this.core.navigation.submissions.getFirst().actorId());
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 0);
        this.pass(261, this.baker, this.beside(this.miner), other);
        assertTrue(this.exchanges.isEmpty(), "ordinary current-stock validation still owns the meeting");
        assertTrue(this.trades.activeActorIds().isEmpty());
    }

    @Test
    void aBuyerWhoseWalkEndsApartFromASellerThatMovedOnWithItsWorkWalksOnceMoreAndThenSaysWhy() {
        // Live 2026-11-29 on the test server: twelve "the buyer did not reach the seller", none saying how the walk had ended. A
        // seller at its work is stopped only once the buyer is within eight blocks, and while it worked no second walk was
        // asked: the buyer stood where the seller had been until the walk's time was up.
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final VillagerInterruptibleWork work = new VillagerInterruptibleWork(Set.of(this.baker.actorId()), Set.of(), (actorId, tick) -> { });
        this.trades.tick(1L, capture, Set.of(), Set.of(), Set.of(), work);
        assertEquals(1, this.core.navigation.submissions.size());

        // The buyer arrives where the seller stood; the seller has gone on with its work, thirty blocks off.
        final VillagerResidentView movedOn = this.at(this.baker, 40.5D, 64.0D);
        final VillagerResidentView arrived = this.beside(this.miner);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.miner.actorId()).getLast());
        final List<String> logged = this.logging(() -> {
            this.trades.tick(21L, VillagerResidentViews.capture(21L, movedOn, arrived), Set.of(), Set.of(), Set.of(), work);
            assertEquals(2, this.core.navigation.submissions.size(), "one more walk, to where the seller stands now");
            assertEquals(40.5D, this.core.navigation.submissions.getLast().target().x());
            assertEquals(Set.of(this.miner.actorId()), this.trades.activeActorIds(), "the seller works on meanwhile");

            // That walk fails too: no third is asked, and the line says how it ended and where the two stand.
            final var second = this.core.navigation.requestsFor(this.miner.actorId()).getLast();
            this.core.navigation.fail(second);
            this.trades.tick(41L, VillagerResidentViews.capture(41L, movedOn, arrived), Set.of(), Set.of(), Set.of(), work);
            assertEquals(2, this.core.navigation.submissions.size());
            assertTrue(this.trades.activeActorIds().isEmpty());
        });
        final String second = this.core.navigation.requestsFor(this.miner.actorId()).getLast().value().toString();
        assertEquals(List.of("Trade walk given up: Resident16 to Resident10: the buyer did not reach the seller (its 2 walks are used up; "
            + "walk 2 of 2 ended navigation_failed_no_route, Core's detail failed, request " + second
            + "; buyer at 12.50,64.00,0.50, seller at 40.50,64.00,0.50, still at its work)."),
            logged.stream().filter(line -> line.startsWith("Trade walk given up")).toList());
    }

    @Test
    void aSellerThatMovedOnOntoAFieldIsNotWalkedToAndTheTimeoutSaysWhereBothStand() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.miner);
        this.lists.tick(1L, capture);
        final VillagerInterruptibleWork work = new VillagerInterruptibleWork(Set.of(this.baker.actorId()), Set.of(), (actorId, tick) -> { });
        this.trades.tick(1L, capture, Set.of(), Set.of(), Set.of(), work);
        final var first = this.core.navigation.requestsFor(this.miner.actorId()).getLast();
        final VillagerResidentView onTheField = this.at(this.baker, 40.5D, 64.0D);
        final VillagerResidentView arrived = this.beside(this.miner);
        this.trades.keepOffFields(view -> view.position().getX() > 30.0D);
        this.core.navigation.arrive(first);
        final List<String> logged = this.logging(() -> {
            this.trades.tick(21L, VillagerResidentViews.capture(21L, onTheField, arrived), Set.of(), Set.of(), Set.of(), work);
            assertEquals(1, this.core.navigation.submissions.size(), "no walk onto the crops");
            assertEquals(Set.of(this.miner.actorId()), this.trades.activeActorIds(), "the buyer waits for the seller to step off");
            final long late = 1L + VillagerNeighbourTrades.WALK_TIMEOUT_TICKS;
            this.trades.tick(late, VillagerResidentViews.capture(late, onTheField, arrived), Set.of(), Set.of(), Set.of(), work);
        });
        assertEquals(List.of("Trade walk given up: Resident16 to Resident10: the buyer did not reach the seller (the walk's 1200 ticks are up; "
            + "walk 1 of 2 ended navigation_arrived, Core's detail arrived, request " + first.value()
            + "; buyer at 12.50,64.00,0.50, seller at 40.50,64.00,0.50, still at its work, on a field)."),
            logged.stream().filter(line -> line.startsWith("Trade walk given up")).toList());
    }

    @Test
    void aWalkNotAskedForWantOfAFloorSaysWhereTheSellerStands() {
        // Live 2026-11-29 on the test server: seven "the seller stands over no floor", none saying where.
        final VillagerResidentView aloft = this.at(this.baker, 10.5D, 100.0D);
        final List<String> logged = this.logging(() -> this.pass(1L, aloft, this.miner));
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertEquals(List.of("Trade walk not asked: Resident16 goes to Resident10 to buy minecraft:bread: the seller stands over no floor "
            + "at 10.50,100.00,0.50."), logged.stream().filter(line -> line.startsWith("Trade walk not asked")).toList());
    }

    /** Runs a body with the lines the owner logs gathered. */
    private List<String> logging(final Runnable work) {
        final List<String> logged = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                logged.add(record.getMessage());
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
            work.run();
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
        return logged;
    }

    /** The view of a resident standing elsewhere on the same row. */
    private VillagerResidentView at(final VillagerResidentView view, final double x, final double y) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), this.world.location(x, y, 0.5D),
            view.phase(), view.onDuty(), view.villageKey(), view.villageCenter());
    }

    private VillagerNeighbourTrades.Summary pass(final long tick, final VillagerResidentView... views) {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(tick, views);
        this.lists.tick(tick, capture);
        this.engagements.expire(tick);
        this.encounters.tick(tick, capture, Set.of(), Set.of(), Map.of(this.baker.actorId(), "a trade", this.miner.actorId(), "a trade"));
        return this.trades.tick(tick, capture, Set.of(), Set.of(), Set.of());
    }

    /** The view two blocks from the baker, where the two stop to deal. */
    private VillagerResidentView beside(final VillagerResidentView view) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), this.world.location(12.5D, 64.0D, 0.5D),
            view.phase(), view.onDuty(), view.villageKey(), view.villageCenter());
    }
}
