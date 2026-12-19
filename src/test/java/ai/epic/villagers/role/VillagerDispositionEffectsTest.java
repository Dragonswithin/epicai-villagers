package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerDispositionStore;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Optional;
import java.util.UUID;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDispositionEffects} and the disposition reads behind it, as a server
 * with no consumer plugin sees them: EpicAI-Minds is the only plugin that sets dispositions
 * ({@code VillagerDispositionService#HOLDER}), so without it every character has none stored.
 * {@link VillagerDispositionStore#forActors} then reads {@link VillagerDisposition#NEUTRAL} for every
 * resident, and at that value each effect, the gift share, the food kept back from a player, the
 * greeting's length and the two trade multipliers ({@code VillagerTradeTerms#askFactor} and
 * {@code VillagerTradeTerms#neighbourAskShare} at Core's shipped factors), returns the behavior without dispositions.
 */
final class VillagerDispositionEffectsTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void aStoreNobodyWroteReadsNeutralForResidentsAndOthers() {
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "baker", "female"), UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        final ActorId resident = new ActorId(UUID.randomUUID());
        final VillagerDispositionStore store = VillagerDispositionStore.none();

        for (final VillagerDisposition kind : VillagerDisposition.values()) {
            final ToDoubleFunction<ActorId> values =
                store.forActors(actorId -> actorId.equals(resident) ? Optional.of(opal) : Optional.empty(), kind);
            assertEquals(VillagerDisposition.NEUTRAL, values.applyAsDouble(resident), kind.name());
            assertEquals(VillagerDisposition.NEUTRAL, values.applyAsDouble(new ActorId(UUID.randomUUID())), kind.name());
            assertEquals(VillagerDisposition.NEUTRAL, store.of(opal.identityId()).value(kind), kind.name());
        }
    }

    @Test
    void atNeutralEveryEffectIsTheBehaviorWithoutDispositions() {
        final double neutral = VillagerDisposition.NEUTRAL;

        assertEquals(6, VillagerDispositionEffects.neighbourShare(6, true, 40, neutral));
        assertEquals(6, VillagerDispositionEffects.neighbourShare(6, false, 40, neutral));
        assertEquals(0, VillagerDispositionEffects.neighbourShare(0, true, 40, neutral));
        assertEquals(VillagerNeedsPolicy.FOOD_NEEDED, VillagerDispositionEffects.playerFoodFloor(neutral));
        assertEquals(60, VillagerDispositionEffects.greetingTicks(60, neutral, 600));
        // At Core's shipped factors a neutral resident asks at value, of a player and of a neighbour.
        assertEquals(1.0D, ai.epic.villagers.economy.VillagerTradeValuesFixture.TERMS.askFactor(neutral), 1.0E-9D);
        assertEquals(1.0D, ai.epic.villagers.economy.VillagerTradeValuesFixture.TERMS.neighbourAskShare(neutral), 1.0E-9D);
    }
    @org.junit.jupiter.api.Test
    void diligenceScalesOnlyOptionalLeisureWithAnExactNeutralAndSafeBounds() {
        assertEquals(0.2D,VillagerDispositionEffects.leisureChance(0.2D,0.5D),1e-9);
        assertEquals(0.4D,VillagerDispositionEffects.leisureChance(0.2D,0.0D),1e-9);
        assertEquals(0.0D,VillagerDispositionEffects.leisureChance(0.2D,1.0D),1e-9);
        assertEquals(1.0D,VillagerDispositionEffects.leisureChance(1.0D,0.0D),1e-9);
        assertEquals(0.2D,VillagerDispositionEffects.leisureChance(0.2D,Double.NaN),1e-9);
    }

}
