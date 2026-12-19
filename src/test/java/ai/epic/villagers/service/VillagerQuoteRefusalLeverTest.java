package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerQuoteBasis;
import ai.epic.villagers.api.VillagerQuoteLine;
import ai.epic.villagers.api.VillagerTradeQuote;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerQuoteRefusalLever}: unset it returns every quote as judged; set, it refuses that resident's next
 * quote that asks the player for something with {@code price_too_low} and the asked payment doubled, leaves another
 * resident's and a gift quote alone, spends one use a time and is bounded and clearable.
 */
final class VillagerQuoteRefusalLeverTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey SHOVEL = new ItemKey("minecraft:wooden_shovel");

    private static VillagerTradeQuote quote(final ActorId actor, final boolean playerPays) {
        final VillagerQuoteBasis basis = VillagerQuoteBasis.values()[0];
        return new VillagerTradeQuote(actor, UUID.randomUUID(), UUID.randomUUID(), 10L,
            List.of(new VillagerQuoteLine(SHOVEL, 1, 1.0D, basis, Optional.empty())),
            playerPays ? List.of(new VillagerQuoteLine(EMERALD, 1, 1.0D, basis, Optional.empty())) : List.of(),
            1.0D, playerPays ? 1.0D : 0.0D, 1.0D, true, Optional.empty(), Optional.empty(), Optional.empty(), List.of());
    }

    @Test
    void itRefusesOnlyTheNamedResidentsNextPaidQuoteWithTheAskedPaymentDoubled() {
        final VillagerQuoteRefusalLever lever = new VillagerQuoteRefusalLever();
        final ActorId vance = new ActorId(UUID.randomUUID());
        final ActorId other = new ActorId(UUID.randomUUID());
        final VillagerTradeQuote judged = quote(vance, true);
        assertSame(judged, lever.apply(judged), "unset, a quote is returned as judged");

        assertEquals(1, lever.set(vance, 1));
        final VillagerTradeQuote others = quote(other, true);
        assertSame(others, lever.apply(others), "another resident's quote is untouched");
        final VillagerTradeQuote gift = quote(vance, false);
        assertSame(gift, lever.apply(gift), "a quote that asks the player for nothing is untouched and spends no use");
        assertEquals(1, lever.remaining(vance));

        final VillagerTradeQuote refused = lever.apply(judged);
        assertFalse(refused.acceptable());
        assertEquals(Optional.of("price_too_low"), refused.refusal());
        assertEquals(Optional.of(List.of(new ExchangeLine(EMERALD, 2))), refused.counterPlayerGives());
        assertTrue(refused.counterResidentGives().isEmpty());
        assertEquals(judged.residentLines(), refused.residentLines());
        assertEquals(judged.playerLines(), refused.playerLines());
        assertEquals(judged.ask(), refused.ask());
        assertEquals(0, lever.remaining(vance));
        assertSame(judged, lever.apply(judged), "one use, then the real judgement again");
    }

    @Test
    void usesAreBoundedAndClearable() {
        final VillagerQuoteRefusalLever lever = new VillagerQuoteRefusalLever();
        final ActorId vance = new ActorId(UUID.randomUUID());
        assertEquals(VillagerQuoteRefusalLever.MAX_USES, lever.set(vance, 500));
        assertEquals(0, lever.set(vance, 0));
        assertEquals(0, lever.remaining(vance));
        assertEquals(0, lever.set(vance, -3));
    }
}
