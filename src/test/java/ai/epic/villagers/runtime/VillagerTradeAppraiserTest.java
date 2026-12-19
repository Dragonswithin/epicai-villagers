package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerQuoteBasis;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTradeAppraiser}: lines are valued by the catalog, a filled wish and
 * the resident's own make; the ask follows shrewdness; refusals come in the order not carried,
 * needed, price; counters and whole-number price terms round in the resident's favour; and an
 * exchange made from the price terms passes the same rule. {@link #appraiser} is the small catalog
 * other tests price with.
 */
final class VillagerTradeAppraiserTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey DIAMOND = new ItemKey("minecraft:diamond");
    private static final ItemKey LOG = new ItemKey("minecraft:spruce_log");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey COBBLE = new ItemKey("minecraft:cobblestone");
    private static final ItemKey FLOWER = new ItemKey("minecraft:poppy");
    /** Core's catalog rows for the items the tests trade, per stack of 64, as the old bundled catalog had them. */
    private static final VillagerTradeValues.Valuation VALUATION = VillagerTradeValuesFixture.valuation(
        Map.of(EMERALD, 32.0D, DIAMOND, 64.0D, LOG, 1.0D, new ItemKey("minecraft:oak_log"), 1.0D, BREAD, 1.0D, COBBLE, 1.0D, new ItemKey("minecraft:iron_ingot"), 8.0D),
        Map.of(EMERALD, Set.of("jeweler"), DIAMOND, Set.of("currency"), LOG, Set.of("forester"),
            new ItemKey("minecraft:oak_log"), Set.of("forester"), BREAD, Set.of("chef"), COBBLE, Set.of("miner")));

    private final VillagerTradeAppraiser appraiser = appraiser();
    private final ActorId actor = ActorId.random();
    private final UUID identity = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();

    /**
     * @return an appraiser over emerald 0.5, diamond 1, and spruce log, oak log, bread and cobblestone 1/64 each, iron 1/8, at Core's
     *     shipped factors: the old catalog's numbers, so every expected price below is unchanged
     */
    static VillagerTradeAppraiser appraiser() {
        return new VillagerTradeAppraiser(() -> Optional.of(VALUATION));
    }

    /** @return the valuation the appraiser reads */
    static VillagerTradeValues.Valuation valuation() {
        return VALUATION;
    }

    @Test
    void valuesLinesByCatalogWishAndOwnMake() {
        final VillagerTradeAppraiser.Trader baker = trader("baker", Map.of(BREAD, 20), 0.5D);
        final VillagerTradeQuote sale = this.quote(baker, List.of(line(BREAD, 16)), List.of(line(EMERALD, 1)));
        assertEquals(VillagerQuoteBasis.OWN_MAKE, sale.residentLines().getFirst().basis());
        assertEquals(16 / 64.0D * 0.8D, sale.gives(), 1.0E-9D);
        assertEquals(VillagerQuoteBasis.CATALOG, sale.playerLines().getFirst().basis());
        assertTrue(sale.acceptable());

        final VillagerTradeAppraiser.Trader hungry = trader("miner", Map.of(EMERALD, 3), 0.5D);
        final VillagerTradeQuote food = this.quote(hungry, List.of(), List.of(line(BREAD, 6), line(FLOWER, 1)));
        assertEquals(VillagerQuoteBasis.WISHED, food.playerLines().getFirst().basis());
        assertEquals((4 * 1.5D + 2) / 64.0D, food.playerLines().getFirst().worth(), 1.0E-9D, "a need of four, the rest at value");
        assertEquals(VillagerQuoteBasis.UNPRICED, food.playerLines().getLast().basis());
        assertTrue(food.acceptable(), "a gift is always taken");
    }

    @Test
    void aStoreSellsAllItSparesAtCatalogWorthAndNoMore() {
        // A baker selling the village's bread: no own-make discount, no food floor beyond the store's, no wish.
        final VillagerTradeAppraiser.Trader store = new VillagerTradeAppraiser.Trader("baker", Map.of(BREAD, 20, COBBLE, 64), 0, 0.5D, VillagerTradeAppraiser.Source.STORE);
        final VillagerTradeQuote sale = this.quote(store, List.of(line(BREAD, 20), line(COBBLE, 64)), List.of(line(EMERALD, 1)));
        assertEquals(VillagerQuoteBasis.CATALOG, sale.residentLines().getFirst().basis());
        assertEquals(84 / 64.0D, sale.gives(), 1.0E-9D);
        assertEquals(VillagerQuoteBasis.CATALOG, sale.playerLines().getFirst().basis());

        final VillagerTradeQuote beyond = this.quote(store, List.of(line(BREAD, 21)), List.of(line(EMERALD, 1)));
        assertEquals(Optional.of(VillagerStoreStock.STORE_SHORT), beyond.refusal());

        final VillagerTradeAppraiser.Trader keeping = new VillagerTradeAppraiser.Trader("baker", Map.of(BREAD, 20), 5, 0.5D, VillagerTradeAppraiser.Source.STORE);
        assertEquals(VillagerStoreStock.STORE_SHORT,
            this.appraiser.judge(keeping, List.of(line(BREAD, 16)), List.of(line(EMERALD, 1))).orElseThrow().code(), "its food floor");
        assertEquals(15, this.appraiser.spare(keeping).getFirst().amount());
    }

    @Test
    void refusesNotCarriedThenNeededThenPrice() {
        final VillagerTradeAppraiser.Trader miner = trader("miner", Map.of(LOG, 2, BREAD, 4, COBBLE, 64), 0.5D);
        assertEquals("item_not_carried", this.quote(miner, List.of(line(LOG, 1), line(DIAMOND, 1)), List.of()).refusal().orElseThrow());
        final VillagerTradeQuote kept = this.quote(miner, List.of(line(LOG, 1)), List.of(line(EMERALD, 1)));
        assertEquals("item_needed", kept.refusal().orElseThrow(), "barricade blocks are kept");
        assertEquals("item_needed", kept.residentLines().getFirst().refusal().orElseThrow());
        assertEquals("item_needed", this.quote(miner, List.of(line(BREAD, 1)), List.of(line(EMERALD, 1))).refusal().orElseThrow());

        final VillagerTradeAppraiser.Trader stocked = trader("guard", Map.of(DIAMOND, 4), 0.5D);
        final VillagerTradeQuote low = this.quote(stocked, List.of(line(DIAMOND, 2)), List.of(line(EMERALD, 3)));
        assertFalse(low.acceptable());
        assertEquals("price_too_low", low.refusal().orElseThrow());
        assertEquals(List.of(line(EMERALD, 4)), low.counterPlayerGives().orElseThrow());
        assertEquals(List.of(line(DIAMOND, 1)), low.counterResidentGives().orElseThrow());
        assertTrue(this.appraiser.judge(stocked, List.of(line(DIAMOND, 2)), List.of(line(EMERALD, 4))).isEmpty());
        assertEquals("price_too_low",
            this.appraiser.judge(stocked, List.of(line(DIAMOND, 2)), List.of(line(EMERALD, 3))).orElseThrow().code());
    }

    @Test
    void theAskFollowsShrewdness() {
        assertEquals(0.75D, VillagerTradeValuesFixture.TERMS.askFactor(0.0D));
        assertEquals(1.0D, VillagerTradeValuesFixture.TERMS.askFactor(0.5D));
        assertEquals(1.25D, VillagerTradeValuesFixture.TERMS.askFactor(1.0D));
        final List<ExchangeLine> two = List.of(line(DIAMOND, 2));
        assertTrue(this.quote(trader("guard", Map.of(DIAMOND, 4), 0.0D), two, List.of(line(EMERALD, 3))).acceptable());
        assertFalse(this.quote(trader("guard", Map.of(DIAMOND, 4), 1.0D), two, List.of(line(EMERALD, 4))).acceptable());
        assertTrue(this.quote(trader("guard", Map.of(DIAMOND, 4), 1.0D), two, List.of(line(EMERALD, 5))).acceptable());
    }

    @Test
    void priceTermsAreWholeNumbersInTheResidentsFavourAndPassTheRule() {
        final Map<ItemKey, Integer> carried = Map.of(LOG, 42, DIAMOND, 3, BREAD, 2, EMERALD, 5);
        assertEquals(new VillagerPriceTerms(LOG, 32, 1, 40), sell(this.prices(trader("miner", carried, 0.5D)), LOG));
        assertEquals(new VillagerPriceTerms(LOG, 25, 1, 40), sell(this.prices(trader("miner", carried, 1.0D)), LOG));
        assertEquals(new VillagerPriceTerms(LOG, 42, 1, 40), sell(this.prices(trader("miner", carried, 0.0D)), LOG));
        assertEquals(new VillagerPriceTerms(DIAMOND, 1, 2, 3), sell(this.prices(trader("miner", carried, 0.5D)), DIAMOND));
        assertEquals(new VillagerPriceTerms(DIAMOND, 1, 3, 3), sell(this.prices(trader("miner", carried, 1.0D)), DIAMOND));

        final VillagerTradeAppraiser.Trader shrewd = trader("miner", carried, 1.0D);
        final VillagerPriceList list = this.prices(shrewd);
        assertEquals(5, list.currencyCarried());
        assertTrue(list.sells().stream().noneMatch(terms -> terms.item().equals(EMERALD)), "the currency is not sold for itself");
        assertTrue(list.spare().stream().noneMatch(spare -> spare.item().equals(BREAD)), "food under its floor is not spare");
        for (VillagerPriceTerms terms : list.sells()) {
            assertTrue(this.appraiser.judge(shrewd, List.of(line(terms.item(), Math.min(terms.items(), terms.available()))),
                List.of(line(EMERALD, terms.currencyAmount()))).isEmpty(), terms.toString());
        }
        final VillagerPriceTerms bread = list.buys().stream().filter(terms -> terms.item().equals(BREAD)).findFirst().orElseThrow();
        assertEquals(2, bread.available(), "it still needs two");
        assertEquals(1, bread.currencyAmount());
        assertTrue(this.appraiser.judge(shrewd, List.of(line(EMERALD, 1)), List.of(line(BREAD, bread.items()))).isEmpty());
        assertEquals("price_too_low",
            this.appraiser.judge(shrewd, List.of(line(EMERALD, 1)), List.of(line(BREAD, bread.items() - 1))).orElseThrow().code());

        assertTrue(this.appraiser.prices(this.actor, this.identity, FLOWER, shrewd).isEmpty(), "an unpriced currency");
    }

    @Test
    void aResidentBuysTheLogsItsVillageWaitsOnAtTheNeedFactor() {
        // the log trade with "Villages and players", at "Existing goods pricing": no new price table.
        final ai.epic.villagers.api.VillagerWish logs = new ai.epic.villagers.api.VillagerWish(
            ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(LOG), 6, 0,
            "a crafter needs logs to repair the village");
        final VillagerTradeAppraiser.Trader plain = trader("baker", Map.of(EMERALD, 5), 0.5D);
        final VillagerTradeAppraiser.Trader buying = plain.buyingFor(List.of(logs));
        // Every resident already wants a few logs as barricade blocks; the village's need is bought first, at the need factor.
        final VillagerPriceTerms terms = this.prices(buying).buys().stream().filter(t -> t.item().equals(LOG)).findFirst().orElseThrow();
        assertTrue(terms.available() >= 6, "the village needs six");
        final var v = this.appraiser.valuation().orElseThrow();
        assertTrue(this.appraiser.receivedWorth(v, buying, List.of(line(LOG, 6)))
            > this.appraiser.receivedWorth(v, plain, List.of(line(LOG, 6))), "the need factor raises what logs are worth to it");
        assertEquals(buying.villageNeeds(), buying.hungry(VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD)
            .toward(VillagerStandings.Toward.NEUTRAL).villageNeeds(), "hunger and standing keep the needs");
        assertTrue(new VillagerTradeAppraiser.Trader("miner", Map.of(), 0, 0.5D, VillagerTradeAppraiser.Source.STORE).buyingFor(List.of(logs))
            .wishes().isEmpty(), "a store weighs no wish");
    }

    @Test
    void withCoresEconomyUnreadableNoPricedTradeIsMade() {
        // Core's economy-service.md, section 10: fail closed; gifts, relief and work go on elsewhere.
        final VillagerTradeAppraiser closed = new VillagerTradeAppraiser(Optional::empty);
        final VillagerTradeAppraiser.Trader baker = trader("baker", Map.of(BREAD, 20), 0.5D);
        final VillagerTradeQuote quote = closed.quote(this.actor, this.identity, this.player, 1L, baker,
            List.of(line(BREAD, 16)), List.of(line(EMERALD, 1)));
        assertFalse(quote.acceptable());
        assertEquals(Optional.of(VillagerTradeValues.UNAVAILABLE), quote.refusal());
        assertEquals(VillagerTradeValues.UNAVAILABLE,
            closed.judge(baker, List.of(line(BREAD, 16)), List.of(line(EMERALD, 1))).orElseThrow().code());
        assertTrue(closed.prices(this.actor, this.identity, EMERALD, baker).isEmpty());
        assertTrue(closed.spare(baker).isEmpty(), "nothing is offered a neighbour either");
        assertEquals(VillagerTradeValues.UNAVAILABLE, new VillagerNeighbourDealRule(closed)
            .terms(baker, 0.5D, trader("miner", Map.of(COBBLE, 64), 0.5D), line(BREAD, 4), COBBLE, 64).code());
    }

    @Test
    void aHungryResidentKeepsItsFoodButForFoodAndPaysMoreForFoodOnlyWhereItMayPay() {
        // "A starving villager should value food over emeralds or other items in a trade or deal".
        final VillagerTradeAppraiser.Trader baker = trader("baker", Map.of(BREAD, 20, EMERALD, 4), 0.5D);
        final VillagerTradeAppraiser.Trader keeps = baker.hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD);
        assertEquals(Optional.of(VillagerTradeAppraiser.STARVING_KEEPS_FOOD),
            this.quote(keeps, List.of(line(BREAD, 2)), List.of(line(EMERALD, 4))).refusal(), "no food for emeralds, at any price");
        assertTrue(this.quote(baker, List.of(line(BREAD, 2)), List.of(line(EMERALD, 4))).acceptable(), "fed, it would sell");
        assertFalse(this.quote(keeps, List.of(line(BREAD, 2)), List.of(line(BREAD, 3))).refusal()
            .filter(VillagerTradeAppraiser.STARVING_KEEPS_FOOD::equals).isPresent(), "food for food is judged as ever");
        assertTrue(this.appraiser.spare(keeps).stream().noneMatch(spare -> spare.item().equals(BREAD)), "it lists no food to spare");

        final VillagerTradeAppraiser.Trader store = new VillagerTradeAppraiser.Trader("baker", Map.of(BREAD, 20), 0, 0.5D,
            VillagerTradeAppraiser.Source.STORE).hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD);
        assertEquals(Optional.of(VillagerTradeAppraiser.VILLAGE_STARVING_KEEPS_FOOD),
            this.quote(store, List.of(line(BREAD, 2)), List.of(line(EMERALD, 4))).refusal(), "nor its village's store");

        final VillagerTradeAppraiser.Trader buyer = trader("miner", Map.of(EMERALD, 3), 0.5D);
        final VillagerTradeQuote paid = this.quote(buyer.hungry(VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD), List.of(), List.of(line(BREAD, 6)));
        assertEquals(VillagerQuoteBasis.STARVING, paid.playerLines().getFirst().basis());
        assertEquals(6 * 3.0D / 64.0D, paid.playerLines().getFirst().worth(), 1.0E-9D, "Core's 300 percent, in place of the need's");
        // Food for food carries no premium, so it is no trade Core is told not to count (villagers-review on f13c167).
        final VillagerTradeQuote swap = this.quote(trader("baker", Map.of(BREAD, 20), 0.5D).hungry(VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD),
            List.of(line(BREAD, 2)), List.of(line(BREAD, 3)));
        assertTrue(swap.playerLines().stream().noneMatch(found -> found.basis() == VillagerQuoteBasis.STARVING), "food for food: no premium");
        final VillagerTradeQuote kept = this.quote(buyer.hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD), List.of(), List.of(line(BREAD, 6)));
        assertEquals(VillagerQuoteBasis.WISHED, kept.playerLines().getFirst().basis(), "a store's keeping hunger pays no premium");
    }

    @Test
    void aHungryResidentBuyingFoodKeepsBackOnlyWhatItsFoodWorkNeeds() {
        final ItemKey hoe = new ItemKey("minecraft:stone_hoe");
        final ItemKey pickaxe = new ItemKey("minecraft:stone_pickaxe");
        final ItemKey sword = new ItemKey("minecraft:iron_sword");
        assertEquals(0, ai.epic.villagers.role.VillagerNeedsPolicy.spareForFood("farmer", Map.of(hoe, 1, pickaxe, 1), hoe), "its hoe");
        assertEquals(1, ai.epic.villagers.role.VillagerNeedsPolicy.spareForFood("farmer", Map.of(hoe, 1, pickaxe, 1), pickaxe),
            "a pickaxe is no farmer's food work");
        assertEquals(0, ai.epic.villagers.role.VillagerNeedsPolicy.spareForFood("guard", Map.of(sword, 1), sword), "a guard's weapon");
        assertEquals(1, ai.epic.villagers.role.VillagerNeedsPolicy.spareForFood("fisherman",
            Map.of(new ItemKey("minecraft:fishing_rod"), 2), new ItemKey("minecraft:fishing_rod")), "one rod kept");
        final VillagerTradeAppraiser.Trader farmer = trader("farmer", Map.of(hoe, 1, pickaxe, 1, EMERALD, 2), 0.5D)
            .hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD);
        assertTrue(this.quote(farmer, List.of(line(pickaxe, 1)), List.of(line(BREAD, 64))).refusal()
            .filter("item_needed"::equals).isEmpty(), "buying food, its pickaxe may go");
        assertEquals(Optional.of("item_needed"), this.quote(farmer, List.of(line(hoe, 1)), List.of(line(BREAD, 64))).refusal(),
            "never its hoe");
        // A guard keeps its torch for the night as ever, but gives it for food when hungry; never its sword.
        final ItemKey torch = new ItemKey("minecraft:torch");
        final VillagerTradeAppraiser.Trader guard = trader("guard", Map.of(torch, 1, sword, 1), 0.5D);
        assertEquals(Optional.of("item_needed"), this.quote(guard, List.of(line(torch, 1)), List.of(line(BREAD, 64))).refusal(),
            "fed, it keeps its torch");
        assertTrue(this.quote(guard.hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD), List.of(line(torch, 1)), List.of(line(BREAD, 64)))
            .refusal().filter("item_needed"::equals).isEmpty(), "hungry, the torch may go for food");
        assertEquals(Optional.of("item_needed"), this.quote(guard.hungry(VillagerTradeAppraiser.Hunger.KEEPS_FOOD), List.of(line(sword, 1)),
            List.of(line(BREAD, 64))).refusal(), "never its sword");
    }

    private VillagerTradeQuote quote(
        final VillagerTradeAppraiser.Trader trader,
        final List<ExchangeLine> residentGives,
        final List<ExchangeLine> playerGives
    ) {
        return this.appraiser.quote(this.actor, this.identity, this.player, 1L, trader, residentGives, playerGives);
    }

    private VillagerPriceList prices(final VillagerTradeAppraiser.Trader trader) {
        return this.appraiser.prices(this.actor, this.identity, EMERALD, trader).orElseThrow();
    }

    private static VillagerPriceTerms sell(final VillagerPriceList list, final ItemKey item) {
        return list.sells().stream().filter(terms -> terms.item().equals(item)).findFirst().orElseThrow();
    }

    private static VillagerTradeAppraiser.Trader trader(final String role, final Map<ItemKey, Integer> carried, final double shrewdness) {
        return new VillagerTradeAppraiser.Trader(role, carried, 4, shrewdness);
    }

    private static ExchangeLine line(final ItemKey item, final int amount) {
        return new ExchangeLine(item, amount);
    }
}
