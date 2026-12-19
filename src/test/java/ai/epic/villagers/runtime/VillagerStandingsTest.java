package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerStanding;
import ai.epic.villagers.economy.VillagerItemMakers;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerStandings}: how a character stands toward another and toward a player, a friend counting as
 * liked, and the ask toward a liked or disliked counterpart scaled by Core's factors, unchanged without them.
 */
final class VillagerStandingsTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private final UUID opal = UUID.randomUUID();
    private final UUID rhys = UUID.randomUUID();
    private final UUID ivy = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final VillagerStandings standings = new VillagerStandings(identity -> identity.equals(this.opal)
        ? VillagerRelations.of(List.of(this.ivy), List.of(), new VillagerStanding(Set.of(), Set.of(this.rhys), Set.of(this.player), Set.of()))
        : VillagerRelations.NONE);

    @Test
    void howACharacterStandsTowardOthers() {
        assertEquals(VillagerStandings.Toward.DISLIKED, this.standings.towardResident(this.opal, this.rhys));
        assertEquals(VillagerStandings.Toward.LIKED, this.standings.towardResident(this.opal, this.ivy), "a friend is liked");
        assertEquals(VillagerStandings.Toward.NEUTRAL, this.standings.towardResident(this.rhys, this.opal));
        assertTrue(this.standings.averse(this.rhys, this.opal), "either way");
        assertTrue(this.standings.fond(this.ivy, this.opal));
        assertFalse(this.standings.averse(this.ivy, this.rhys));
        assertEquals(VillagerStandings.Toward.LIKED, this.standings.towardPlayer(this.opal, this.player));
    }

    @Test
    void theAskTowardALikedPlayerFollowsCoresFactorAndNothingWithout() {
        final List<ExchangeLine> loaves = List.of(new ExchangeLine(BREAD, 32));
        final List<ExchangeLine> emerald = List.of(new ExchangeLine(EMERALD, 1));
        final VillagerTradeAppraiser.Trader baker = new VillagerTradeAppraiser.Trader("farmer", Map.of(BREAD, 64), 4, 0.9D);
        final VillagerTradeAppraiser plain = appraiser(VillagerTradeValuesFixture.FACTORS);
        assertEquals(plain.quote(ai.epic.core.api.actor.ActorId.random(), this.opal, this.player, 0L, baker, loaves, emerald).ask(),
            plain.quote(ai.epic.core.api.actor.ActorId.random(), this.opal, this.player, 0L, baker.toward(VillagerStandings.Toward.LIKED), loaves, emerald).ask(), 1.0E-9D,
            "no factor in Core: no change");

        final Map<String, Double> factors = new HashMap<>(VillagerTradeValuesFixture.FACTORS);
        factors.put(VillagerStandings.LIKED_KEY, 50.0D);
        factors.put(VillagerStandings.DISLIKED_KEY, 200.0D);
        final VillagerTradeAppraiser scaled = appraiser(factors);
        final double ask = scaled.quote(ai.epic.core.api.actor.ActorId.random(), this.opal, this.player, 0L, baker, loaves, emerald).ask();
        assertEquals(ask / 2.0D, scaled.quote(ai.epic.core.api.actor.ActorId.random(), this.opal, this.player, 0L, baker.toward(VillagerStandings.Toward.LIKED), loaves, emerald)
            .ask(), 1.0E-9D);
        assertEquals(ask * 2.0D, scaled.quote(ai.epic.core.api.actor.ActorId.random(), this.opal, this.player, 0L, baker.toward(VillagerStandings.Toward.DISLIKED), loaves,
            emerald).ask(), 1.0E-9D);
    }

    private static VillagerTradeAppraiser appraiser(final Map<String, Double> factors) {
        final VillagerTradeValues.Valuation valuation = new VillagerTradeValues.Valuation(
            VillagerTradeValuesFixture.snapshot(Map.of(EMERALD, 32.0D, BREAD, 1.0D), factors), VillagerTradeValuesFixture.TERMS,
            VillagerItemMakers.of(Map.of()));
        return new VillagerTradeAppraiser(() -> Optional.of(valuation));
    }
}
