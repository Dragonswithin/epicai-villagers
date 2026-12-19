package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerNeighbourDealRule}: the seller's floor and the buyer's ceiling are
 * whole counts of the payment item; the price takes the seller's share of the gap by the two
 * shrewdness values; a generous seller asks less and a stingy one more; a buyer that would not pay
 * the floor, cannot spare it, or offers something unpriced gets no deal with its code; and rounds
 * run from 1 to 4.
 */
final class VillagerNeighbourDealRuleTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey DIAMOND = new ItemKey("minecraft:diamond");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey COBBLE = new ItemKey("minecraft:cobblestone");

    private final VillagerNeighbourDealRule rule = new VillagerNeighbourDealRule(VillagerTradeAppraiserTest.appraiser());

    @Test
    void floorAndCeilingAreWholeCountsAndAFairPairMeetsAtValue() {
        final VillagerNeighbourDealRule.Terms terms = this.diamonds(1, 0.5D, 0.5D, 0.5D, 10);
        assertTrue(terms.deal());
        assertEquals(2, terms.sellerFloor());
        assertEquals(2, terms.buyerCeiling());
        assertEquals(2, terms.price());
        assertEquals(1, terms.rounds(), "no gap, so nothing was haggled over");
    }

    @Test
    void thePriceTakesTheSellersShareOfTheGapByShrewdness() {
        // Four loaves a hungry miner needs (worth 1.5 times to it) from a baker who makes them (0.8), paid in cobblestone.
        assertEquals(new VillagerNeighbourDealRule.Terms(true, "agreed", 4, 7, 6, 3), this.bread(0.5D, 0.5D, 64));
        assertEquals(new VillagerNeighbourDealRule.Terms(true, "agreed", 4, 10, 10, 3), this.bread(1.0D, 0.0D, 64));
        assertEquals(new VillagerNeighbourDealRule.Terms(true, "agreed", 3, 6, 3, 3), this.bread(0.0D, 1.0D, 64));
        assertEquals(new VillagerNeighbourDealRule.Terms(true, "agreed", 3, 10, 7, 1), this.bread(0.0D, 0.0D, 64));
        assertEquals(4, this.bread(1.0D, 1.0D, 64).rounds());
        assertEquals(5, this.bread(0.5D, 0.5D, 5).price(), "never more than the buyer can spare");
    }

    @Test
    void aGenerousSellerAsksLessAndAStingyOneMore() {
        assertEquals(8, this.diamonds(4, 0.5D, 0.5D, 0.5D, 64).sellerFloor());
        assertEquals(6, this.diamonds(4, 0.5D, 1.0D, 0.5D, 64).sellerFloor());
        assertEquals(10, this.diamonds(4, 0.5D, 0.0D, 0.5D, 64).sellerFloor());
        assertFalse(this.diamonds(4, 0.5D, 0.0D, 0.5D, 64).deal());
    }

    @Test
    void noDealNamesWhy() {
        final VillagerNeighbourDealRule.Terms dear = this.diamonds(1, 1.0D, 0.5D, 0.5D, 10);
        assertFalse(dear.deal());
        assertEquals("price_too_low", dear.code());
        assertEquals(3, dear.sellerFloor());
        assertEquals(2, dear.buyerCeiling());
        final VillagerNeighbourDealRule.Terms poor = this.diamonds(1, 0.5D, 0.5D, 0.5D, 1);
        assertEquals("nothing_to_pay", poor.code());
        assertEquals(2, poor.sellerFloor());
        assertEquals(1, poor.buyerCeiling());
        final VillagerNeighbourDealRule.Terms flowers = this.rule.terms(trader("guard", Map.of(DIAMOND, 4), 0.5D), 0.5D,
            trader("guard", Map.of(), 0.5D), new ExchangeLine(DIAMOND, 1), new ItemKey("minecraft:poppy"), 9);
        assertFalse(flowers.deal());
        assertEquals(0, flowers.buyerCeiling());
    }

    private VillagerNeighbourDealRule.Terms diamonds(
        final int amount, final double sellerShrewd, final double sellerGenerous, final double buyerShrewd, final int spare
    ) {
        return this.rule.terms(trader("guard", Map.of(DIAMOND, 4), sellerShrewd), sellerGenerous,
            trader("guard", Map.of(EMERALD, spare), buyerShrewd), new ExchangeLine(DIAMOND, amount), EMERALD, spare);
    }

    private VillagerNeighbourDealRule.Terms bread(final double sellerShrewd, final double buyerShrewd, final int spare) {
        return this.rule.terms(trader("baker", Map.of(BREAD, 20), sellerShrewd), 0.5D,
            trader("miner", Map.of(COBBLE, spare), buyerShrewd), new ExchangeLine(BREAD, 4), COBBLE, spare);
    }

    private static VillagerTradeAppraiser.Trader trader(final String role, final Map<ItemKey, Integer> carried, final double shrewdness) {
        return new VillagerTradeAppraiser.Trader(role, carried, 4, shrewdness);
    }
}
