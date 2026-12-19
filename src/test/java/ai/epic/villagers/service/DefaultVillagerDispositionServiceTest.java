package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerDispositionStore;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link DefaultVillagerDispositionService} and {@link VillagerDispositionStore}: only
 * EpicAI-Minds sets dispositions, only for a recorded character and within 0.0 to 1.0; a set replaces
 * the whole set and survives a reload; an unset character reads neutral; a reload drops characters no
 * longer in the roster; and a retired character is forgotten.
 */
@ExtendWith(VillagerTestDatabase.class)
final class DefaultVillagerDispositionServiceTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void setsReadsAndKeepsACharactersDispositions(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "baker", "female"), UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        roster.put(opal);
        final VillagerDispositionStore store = new VillagerDispositionStore(database);
        store.load(Set.of(opal.identityId()));
        final DefaultVillagerDispositionService service =
            new DefaultVillagerDispositionService(store, roster, () -> true, Logger.getLogger("test"));

        assertEquals(VillagerDisposition.NEUTRAL, service.get(opal.identityId()).value().orElseThrow().value(VillagerDisposition.GENEROSITY));
        assertEquals("holder_not_allowed", service.set(new PluginKey("other-plugin"), opal.identityId(),
            Map.of(VillagerDisposition.GENEROSITY, 0.1D)).code());
        assertEquals("resident_not_found", service.set(VillagerDispositionService.HOLDER, UUID.randomUUID(),
            Map.of(VillagerDisposition.GENEROSITY, 0.1D)).code());
        assertEquals(ApiOutcome.INVALID, service.set(VillagerDispositionService.HOLDER, opal.identityId(),
            Map.of(VillagerDisposition.GENEROSITY, 1.5D)).outcome());

        final VillagerDispositions stingy = service.set(VillagerDispositionService.HOLDER, opal.identityId(),
            Map.of(VillagerDisposition.GENEROSITY, 0.1D, VillagerDisposition.SOCIABILITY, 0.9D)).value().orElseThrow();
        assertEquals(0.1D, stingy.value(VillagerDisposition.GENEROSITY));
        assertEquals(VillagerDispositionService.HOLDER, stingy.setBy().orElseThrow());

        final VillagerDispositionStore reloaded = new VillagerDispositionStore(database);
        reloaded.load(Set.of(opal.identityId()));
        assertEquals(0.9D, reloaded.of(opal.identityId()).value(VillagerDisposition.SOCIABILITY));

        service.set(VillagerDispositionService.HOLDER, opal.identityId(), Map.of(VillagerDisposition.SOCIABILITY, 0.2D));
        assertEquals(VillagerDisposition.NEUTRAL, store.of(opal.identityId()).value(VillagerDisposition.GENEROSITY));
        assertEquals("server_thread_required", new DefaultVillagerDispositionService(store, roster, () -> false,
            Logger.getLogger("test")).get(opal.identityId()).code());
    }

    @Test
    void aReloadDropsCharactersNoLongerInTheRosterAndARetiredOneIsForgotten(final VillagerDatabase database) throws Exception {
        final UUID living = UUID.randomUUID();
        final UUID dead = UUID.randomUUID();
        final VillagerDispositionStore store = new VillagerDispositionStore(database);
        store.load(Set.of());
        store.set(new VillagerDispositions(living, Map.of(VillagerDisposition.GENEROSITY, 0.8D), java.util.Optional.of(VillagerDispositionService.HOLDER)));
        store.set(new VillagerDispositions(dead, Map.of(VillagerDisposition.GENEROSITY, 0.2D), java.util.Optional.of(VillagerDispositionService.HOLDER)));

        final VillagerDispositionStore reloaded = new VillagerDispositionStore(database);
        reloaded.load(Set.of(living));
        assertEquals(0.8D, reloaded.of(living).value(VillagerDisposition.GENEROSITY));
        assertTrue(reloaded.of(dead).values().isEmpty());

        reloaded.forget(living);
        assertTrue(reloaded.of(living).values().isEmpty());
        final VillagerDispositionStore again = new VillagerDispositionStore(database);
        again.load(Set.of(living, dead));
        assertTrue(again.of(living).values().isEmpty());
        assertTrue(again.of(dead).values().isEmpty());
    }
}
