package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerHireOffer;
import ai.epic.villagers.api.VillagerHireTerms;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerHirePrices}: the wage is a minute's keep in loaves from Core's factors, doubled to guard, and no
 * hire is priced without those factors.
 */
final class VillagerHirePricesTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);

    @Test
    void theWageIsAMinutesKeepAndAGuardAsksMore() {
        final Map<String, Double> factors = new HashMap<>(VillagerTradeValuesFixture.FACTORS);
        factors.put(VillagerHireRule.LOAVES_KEY, 2.0D);
        factors.put(VillagerHireRule.GUARD_KEY, 2.0D);
        final VillagerHirePrices prices = prices(factors);

        // A loaf is worth 1/64; an emerald 0.5, so 16 minutes of a porter at two loaves a minute.
        final VillagerHireOffer offer = prices.offer(this.farmer, UUID.randomUUID(), Map.of(), EMERALD, 0.5D, VillagerStandings.Toward.NEUTRAL, 0L).orElseThrow();
        assertEquals(List.of(new VillagerHireTerms(VillagerHireWork.PORTER, 10, 1)), offer.works(),
            "ten whole minutes left before its night at 12,500");
        assertEquals(Map.of(VillagerHireWork.GUARD, VillagerHireRule.NOT_ARMED), offer.unavailable());
        assertEquals(10 * 1_200, offer.maxTicks());

        final VillagerTradeQuote cheap = prices.quote(this.farmer, UUID.randomUUID(), UUID.randomUUID(), Map.of(), VillagerHireWork.PORTER,
            6_000, List.of(new ExchangeLine(BREAD, 5)), 0.5D, VillagerStandings.Toward.NEUTRAL, 0L, 1L).orElseThrow();
        assertEquals(Optional.of("price_too_low"), cheap.refusal());
        assertEquals(List.of(new ExchangeLine(BREAD, 10)), cheap.counterPlayerGives().orElseThrow());
        final VillagerTradeQuote guard = prices.quote(this.farmer, UUID.randomUUID(), UUID.randomUUID(),
            Map.of(new ItemKey("minecraft:stone_sword"), 1), VillagerHireWork.GUARD, 6_000, List.of(new ExchangeLine(BREAD, 20)), 0.5D, VillagerStandings.Toward.NEUTRAL, 0L, 1L)
            .orElseThrow();
        assertTrue(guard.acceptable(), "five minutes of an armed guard for twenty loaves");
        assertEquals(Optional.of(VillagerHireRule.HIRE_TOO_LONG), prices.quote(this.farmer, UUID.randomUUID(), UUID.randomUUID(), Map.of(),
            VillagerHireWork.PORTER, 13_200, List.of(new ExchangeLine(EMERALD, 9)), 0.5D, VillagerStandings.Toward.NEUTRAL, 0L, 1L).orElseThrow().refusal());
    }

    @Test
    void theLastGuardOnWatchIsNotHiredToGuard() {
        // Minds, as director, 2026-11-15: a player must not hire a village's whole patrol away.
        final Map<String, Double> factors = new HashMap<>(VillagerTradeValuesFixture.FACTORS);
        factors.put(VillagerHireRule.LOAVES_KEY, 2.0D);
        factors.put(VillagerHireRule.GUARD_KEY, 2.0D);
        final VillagerTradeValues.Valuation valuation = new VillagerTradeValues.Valuation(
            VillagerTradeValuesFixture.snapshot(Map.of(EMERALD, 32.0D, BREAD, 1.0D), factors), VillagerTradeValuesFixture.TERMS,
            ai.epic.villagers.economy.VillagerItemMakers.of(Map.of()));
        final VillagerResidentView guard = VillagerResidentViews.view(this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        final VillagerHirePrices prices = new VillagerHirePrices(new VillagerTradeAppraiser(() -> Optional.of(valuation)), view -> true);
        final VillagerHireOffer offer = prices.offer(guard, UUID.randomUUID(), Map.of(), EMERALD, 0.5D, VillagerStandings.Toward.NEUTRAL, 0L)
            .orElseThrow();
        assertEquals(VillagerHireRule.LAST_GUARD_ON_WATCH, offer.unavailable().get(VillagerHireWork.GUARD));
        assertEquals(Optional.of(VillagerHireRule.LAST_GUARD_ON_WATCH), prices.quote(guard, UUID.randomUUID(), UUID.randomUUID(), Map.of(),
            VillagerHireWork.GUARD, 6_000, List.of(new ExchangeLine(BREAD, 20)), 0.5D, VillagerStandings.Toward.NEUTRAL, 0L, 1L)
            .orElseThrow().refusal());
    }

    @Test
    void noHireIsPricedWithoutCoresFactors() {
        final VillagerHirePrices prices = prices(VillagerTradeValuesFixture.FACTORS);
        assertTrue(prices.offer(this.farmer, UUID.randomUUID(), Map.of(), EMERALD, 0.5D, VillagerStandings.Toward.NEUTRAL, 0L).isEmpty());
        assertTrue(prices.quote(this.farmer, UUID.randomUUID(), UUID.randomUUID(), Map.of(), VillagerHireWork.PORTER, 1_200,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 0L, 1L).isEmpty());
    }

    private static VillagerHirePrices prices(final Map<String, Double> factors) {
        final VillagerTradeValues.Valuation valuation = new VillagerTradeValues.Valuation(
            VillagerTradeValuesFixture.snapshot(Map.of(EMERALD, 32.0D, BREAD, 1.0D), factors), VillagerTradeValuesFixture.TERMS,
            ai.epic.villagers.economy.VillagerItemMakers.of(Map.of()));
        return new VillagerHirePrices(new VillagerTradeAppraiser(() -> Optional.of(valuation)));
    }
}
