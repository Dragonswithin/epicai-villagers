package ai.epic.villagers.economy;

import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.core.api.economy.ValueEntry;
import ai.epic.core.api.economy.ValueKey;
import ai.epic.core.api.inventory.ItemKey;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Test-only economy for Villagers: a Core {@link EconomySnapshot} built from per-stack values with movement off, and the
 * ten {@code villagers.*} factors at Core's shipped defaults (Core's {@code config.yml}, {@code economy.factors}), which
 * equal the constants Villagers used before Core owned them. Tests that priced with the old catalog are fed this, so
 * their expected numbers stand unchanged (Core's {@code economy-service.md}, section 10, Villagers' check).
 */
public final class VillagerTradeValuesFixture {
    /** Core's shipped defaults for Villagers' factors. */
    public static final Map<String, Double> FACTORS = Map.of(
        "villagers.need-factor", 1.5D,
        "villagers.want-factor", 1.25D,
        "villagers.own-make-factor", 0.8D,
        "villagers.ask-at-lowest-shrewdness", 0.75D,
        "villagers.ask-shrewdness-span", 0.5D,
        "villagers.neighbour-ask-at-lowest-generosity", 1.25D,
        "villagers.neighbour-ask-generosity-span", 0.5D,
        "villagers.neighbour-gap-share-when-both-meek", 0.5D,
        "villagers.neighbour-max-payment", 2304.0D,
        "villagers.starving-food-percent", 300.0D);

    /** The terms the default factors give. */
    public static final VillagerTradeTerms TERMS = VillagerTradeTerms.read(snapshot(Map.of(), FACTORS)).orElseThrow();

    private VillagerTradeValuesFixture() {
    }

    /**
     * @param perStack base value of a stack of 64, by item
     * @param factors factor values by key after {@code economy.factors.}
     * @return a snapshot with every index 1 and no money scale
     */
    public static EconomySnapshot snapshot(final Map<ItemKey, Double> perStack, final Map<String, Double> factors) {
        final Map<ValueKey, ValueEntry> values = new HashMap<>();
        perStack.forEach((item, value) -> values.put(ValueKey.of(item),
            new ValueEntry(ValueKey.of(item), 64, value, 1.0D, value / 64.0D)));
        return new EconomySnapshot(1L, Instant.EPOCH, false, List.of(new ValueKey("minecraft:diamond"), new ValueKey("minecraft:emerald")),
            values, factors);
    }

    /**
     * @param perStack base value of a stack of 64, by item
     * @param makers roles that make each item
     * @return a valuation at the default factors
     */
    public static VillagerTradeValues.Valuation valuation(final Map<ItemKey, Double> perStack, final Map<ItemKey, Set<String>> makers) {
        return new VillagerTradeValues.Valuation(snapshot(perStack, FACTORS), TERMS, VillagerItemMakers.of(makers));
    }
}
