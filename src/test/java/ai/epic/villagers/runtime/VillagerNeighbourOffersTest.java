package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerNeighbourOffers} with neutral dispositions and the test catalog's prices: a
 * resident's side lists its wishes needs first and spares nothing it holds for work under way; a seller that
 * spares what a wish accepts offers it for something the buyer spares, never for the wished item itself; and no
 * offer is made when the seller spares nothing the wish accepts or the buyer has nothing to pay with. A resident
 * neither sells nor pays with what one of its own needs names, keeps the better of two tools of its trade, and a tool
 * reserved for its second job is no goods.
 */
final class VillagerNeighbourOffersTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey COBBLESTONE = new ItemKey("minecraft:cobblestone");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 6, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private final Set<ItemKey> reserved = new HashSet<>();
    private final VillagerNeighbourOffers offers = new VillagerNeighbourOffers(
        this.core.inventory, actorId -> ApiResult.success(this.wishes.getOrDefault(actorId, List.of())), actorId -> this.reserved,
        VillagerDispositions::neutral, VillagerTradeAppraiserTest.appraiser());
    private final VillagerWish wantsBread = new VillagerWish(
        VillagerWishKind.WANT, VillagerWishPurpose.FOOD, List.of(BREAD), 4, 0, "a miner wants bread");

    VillagerNeighbourOffersTest() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 20);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 64);
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
    void neighbourQuotesOnlyCurrentUnreservedGoodsAndWaitsOnAnUnreadableBody(
        final ai.epic.villagers.storage.VillagerDatabase database
    ) throws java.io.IOException {
        final var ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 0L,
            java.util.logging.Logger.getLogger("test"));
        final var seller = baker.resident().identityId();
        ledger.receiving(new ai.epic.core.api.trade.ExchangeRequestId(java.util.UUID.randomUUID()),
            ai.epic.villagers.api.VillagerRequestId.random(), seller, java.util.UUID.randomUUID(),
            List.of(new VillagerObligations.Line(BREAD, 20, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(ledger).inventory(core.inventory,
            actor -> Optional.of(actor.equals(baker.actorId()) ? seller : miner.resident().identityId()));
        final var market = new VillagerNeighbourOffers(inventory, actor -> ApiResult.success(List.of()),
            actor -> reserved, VillagerDispositions::neutral, VillagerTradeAppraiserTest.appraiser());
        final var buyer = market.side(miner);
        assertTrue(market.offer(market.side(baker), buyer, wantsBread).isEmpty());
        core.inventory.carry(baker.actorId(), BREAD.value(), 40);
        core.inventory.unreadable.add(baker.actorId());
        assertTrue(market.offer(market.side(baker), buyer, wantsBread).isEmpty());
        core.inventory.unreadable.clear();
        final var sale = market.side(baker);
        assertEquals(20, sale.trader().carried().get(BREAD));
        final var offer = market.offer(sale, buyer, wantsBread).orElseThrow();
        assertEquals(BREAD, offer.goods().item());
        assertEquals(COBBLESTONE, offer.payment());
        reserved.add(BREAD);
        assertTrue(market.offer(market.side(baker), buyer, wantsBread).isEmpty(), "work reservations still take priority");
        assertEquals(0, core.inventory.snapshotReads.getOrDefault(baker.actorId(), 0));
        assertEquals(4, core.inventory.aggregateReads.getOrDefault(baker.actorId(), 0));
    }

    @Test
    void aSideListsNeedsFirstAndSparesNothingHeldForWork() {
        final VillagerWish need = new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(new ItemKey("minecraft:wooden_pickaxe")), 1, 0, "a miner needs a pickaxe");
        this.wishes.put(this.miner.actorId(), List.of(this.wantsBread, need));
        final VillagerNeighbourOffers.Side side = this.offers.side(this.miner);
        assertEquals(List.of(need, this.wantsBread), side.wishes());
        assertTrue(side.spare().stream().anyMatch(line -> line.item().equals(COBBLESTONE)));
        this.reserved.add(COBBLESTONE);
        assertFalse(this.offers.side(this.miner).spare().stream().anyMatch(line -> line.item().equals(COBBLESTONE)));
    }

    @Test
    void aResidentNeitherSellsNorPaysWithWhatOneOfItsOwnNeedsNames() {
        // Live 2026-11-29 on the test server: a guard withdrew four wheat for his own spare straw bed and sold them 17 minutes
        // later. Iron stands for the wheat here: the test catalog prices iron, and only priced goods are offered.
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        final VillagerWish ownNeed = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(iron), 3, 2,
            "a crafter needs iron ingots to make minecraft:bucket");
        final VillagerWish bakersNeed = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(iron), 2, 0,
            "a smelter keeps a furnace for the village");
        this.core.inventory.carry(this.miner.actorId(), iron.value(), 2);
        assertEquals(iron, this.offers.offer(this.offers.side(this.miner), this.offers.side(this.baker), bakersNeed).orElseThrow().goods().item(),
            "by its role the iron is spare, and it sells it");

        this.wishes.put(this.miner.actorId(), List.of(ownNeed));
        final VillagerNeighbourOffers.Side keeps = this.offers.side(this.miner);
        assertFalse(keeps.spare().stream().anyMatch(line -> line.item().equals(iron)), "its own need names the iron");
        assertTrue(keeps.spare().stream().anyMatch(line -> line.item().equals(COBBLESTONE)), "what no need names is still goods");
        assertTrue(this.offers.offer(keeps, this.offers.side(this.baker), bakersNeed).isEmpty(), "so it sells none of it");
        // Nor does it pay with it: with nothing else in its pockets it has nothing to pay for bread with.
        this.core.inventory.carry(this.miner.actorId(), COBBLESTONE.value(), 0);
        assertTrue(this.offers.offer(this.offers.side(this.baker), this.offers.side(this.miner), this.wantsBread).isEmpty());
        // A wishlist that lags a delivery keeps back what the need wants and no more: the rest is goods again.
        this.core.inventory.carry(this.miner.actorId(), iron.value(), 5);
        assertEquals(2, this.offers.side(this.miner).spare().stream().filter(line -> line.item().equals(iron)).findFirst().orElseThrow().amount());
        this.wishes.remove(this.miner.actorId());
        assertEquals(iron, this.offers.offer(this.offers.side(this.baker), this.offers.side(this.miner), this.wantsBread).orElseThrow().payment(),
            "without the need the iron is what it would pay with");
    }

    @Test
    void ofTwoPickaxesAMinerOffersTheLesserAndAToolHeldForASecondJobIsNoGoods() {
        // Live 2026-11-29 on the test server: Robert, Stonefield's only miner, who also digs its dirt pit, paid for a stone pickaxe
        // with his wooden shovel at 20:39:31, sold the stone pickaxe back for the shovel, and paid with the shovel again.
        final ItemKey stone = new ItemKey("minecraft:stone_pickaxe");
        final ItemKey wooden = new ItemKey("minecraft:wooden_pickaxe");
        final ItemKey shovel = new ItemKey("minecraft:wooden_shovel");
        this.core.inventory.carry(this.miner.actorId(), stone.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), wooden.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), shovel.value(), 1);
        final Set<ItemKey> goods = this.offers.spareItems(this.miner);
        assertFalse(goods.contains(stone), "the better pickaxe is kept");
        assertTrue(goods.contains(wooden), "the lesser is offered");
        assertTrue(goods.contains(shovel), "no role keeps a shovel");
        // What the host reserves for a pit digger (VillagerDirtPit#reservedTools) or a stand-in miner is never offered.
        this.reserved.add(shovel);
        assertFalse(this.offers.spareItems(this.miner).contains(shovel));
        this.core.inventory.carry(this.miner.actorId(), wooden.value(), 0);
        assertFalse(this.offers.spareItems(this.miner).contains(stone), "nor is its only pickaxe");
    }

    @Test
    void aSellerOffersWhatAWishAcceptsForWhatTheBuyerSpares() {
        final Optional<VillagerNeighbourOffers.Offer> offer =
            this.offers.offer(this.offers.side(this.baker), this.offers.side(this.miner), this.wantsBread);
        assertEquals(BREAD, offer.orElseThrow().goods().item());
        assertTrue(offer.orElseThrow().goods().amount() >= 1 && offer.orElseThrow().goods().amount() <= 4);
        assertEquals(COBBLESTONE, offer.orElseThrow().payment());
    }

    @Test
    void aRefusedPreferredGoodDoesNotHideAnAffordableAlternative() {
        final ItemKey diamond = new ItemKey("minecraft:diamond");
        this.core.inventory.carry(this.baker.actorId(), diamond.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), COBBLESTONE.value(), 8);
        final var seller = this.offers.side(this.baker);
        final var buyer = this.offers.side(this.miner);
        final var preferred = new VillagerWish(
            VillagerWishKind.WANT, VillagerWishPurpose.FOOD, List.of(diamond), 4, 0, "preferred item");
        final var alternatives = new VillagerWish(
            VillagerWishKind.WANT, VillagerWishPurpose.FOOD, List.of(diamond, BREAD), 4, 0, "either item");
        assertFalse(this.offers.offer(seller, buyer, preferred).orElseThrow().terms().deal());
        final var offer = this.offers.offer(seller, buyer, alternatives).orElseThrow();
        assertEquals(BREAD, offer.goods().item());
        assertTrue(offer.terms().deal());
    }

    @Test
    void noOfferWithoutGoodsOrWithoutPayment() {
        assertTrue(this.offers.offer(this.offers.side(this.miner), this.offers.side(this.baker), this.wantsBread).isEmpty(),
            "the miner spares no bread");
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 0);
        assertTrue(this.offers.offer(this.offers.side(this.baker), this.offers.side(this.miner), this.wantsBread).isEmpty(),
            "the miner has nothing to pay with");
    }

    @Test
    void aHungrySellerSparesNoFoodAndAHungryVillageWishesForFoodFirst() {
        // "A starving villager should value food over emeralds or other items in a trade or deal".
        this.offers.hungry(actorId -> actorId.equals(this.baker.actorId()), village -> true);
        assertTrue(this.offers.offer(this.offers.side(this.baker), this.offers.side(this.miner), this.wantsBread).isEmpty(),
            "the hungry baker sells no bread for cobblestone");
        final VillagerWish need = new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(new ItemKey("minecraft:wooden_pickaxe")), 1, 0, "a miner needs a pickaxe");
        this.wishes.put(this.miner.actorId(), List.of(need, this.wantsBread));
        assertEquals(List.of(this.wantsBread, need), this.offers.side(this.miner).wishes(), "food first in a village with anyone hungry");
        this.offers.hungry(actorId -> actorId.equals(this.miner.actorId()), village -> true);
        assertEquals(ai.epic.villagers.api.VillagerQuoteBasis.STARVING, VillagerTradeAppraiserTest.appraiser().received(
            VillagerTradeAppraiserTest.valuation(), this.offers.side(this.miner).trader(), List.of(new ai.epic.core.api.trade.ExchangeLine(BREAD, 2))).getFirst().basis(),
            "a hungry buyer values the bread above its worth");
    }
}
