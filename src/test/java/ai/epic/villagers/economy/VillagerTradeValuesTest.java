package ai.epic.villagers.economy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTradeValues}, {@link VillagerTradeTerms} and {@link VillagerItemMakers}: one snapshot a
 * tick; a refused snapshot or a missing factor gives no valuation; Core's shipped factors give the old constants; and
 * the bundled makers table lists every item the old catalog did, the diamond as currency.
 */
final class VillagerTradeValuesTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");

    @Test
    void oneSnapshotATickAndNoneWhileCoreRefusesOrAFactorIsMissing() {
        final long[] tick = {1L};
        final int[] reads = {0};
        final ApiResult<EconomySnapshot>[] answer = new ApiResult[] {
            ApiResult.success(VillagerTradeValuesFixture.snapshot(Map.of(EMERALD, 32.0D), VillagerTradeValuesFixture.FACTORS))};
        final VillagerTradeValues values = new VillagerTradeValues(() -> {
            reads[0]++;
            return answer[0];
        }, () -> tick[0], VillagerItemMakers.of(Map.of(EMERALD, Set.of("miner"))), Logger.getLogger("test"));
        final VillagerTradeValues.Valuation first = values.now().orElseThrow();
        assertSame(first, values.now().orElseThrow(), "one decision, one generation");
        assertEquals(1, reads[0]);
        assertEquals(0.5D, first.perItem(EMERALD).getAsDouble(), 1.0E-12D, "an emerald is worth half a diamond at base");
        assertEquals(Set.of("miner"), first.makers(EMERALD));

        tick[0]++;
        answer[0] = ApiResult.failure(ApiOutcome.UNAVAILABLE, "economy_unavailable", "not adopted");
        assertTrue(values.now().isEmpty());

        tick[0]++;
        final Map<String, Double> lacking = new HashMap<>(VillagerTradeValuesFixture.FACTORS);
        lacking.remove("villagers.want-factor");
        answer[0] = ApiResult.success(VillagerTradeValuesFixture.snapshot(Map.of(EMERALD, 32.0D), lacking));
        assertTrue(values.now().isEmpty(), "a missing factor is never filled with a number of Villagers' own");
    }

    @Test
    void coresShippedFactorsAreTheOldConstants() {
        final VillagerTradeTerms terms = VillagerTradeValuesFixture.TERMS;
        assertEquals(1.5D, terms.needFactor());
        assertEquals(1.25D, terms.wantFactor());
        assertEquals(0.8D, terms.ownMakeFactor());
        assertEquals(1.0D, terms.askFactor(0.5D), 1.0E-12D);
        assertEquals(1.25D, terms.neighbourAskShare(0.0D), 1.0E-12D);
        assertEquals(0.75D, terms.neighbourAskShare(1.0D), 1.0E-12D);
        assertEquals(2_304, terms.neighbourMaxPayment());
    }

    @Test
    void theBundledMakersTableListsEveryItemOfTheOldCatalog() throws Exception {
        final VillagerItemMakers makers = VillagerItemMakers.load(VillagerTradeValuesTest.class.getClassLoader());
        assertEquals(1_292, makers.size());
        assertEquals(Set.of("currency"), makers.of(new ItemKey("minecraft:diamond")));
        assertEquals(Set.of("miner"), makers.of(EMERALD));
        assertEquals(Optional.empty(), Optional.of(makers.of(new ItemKey("minecraft:barrier"))).filter(roles -> !roles.isEmpty()));
    }
}
