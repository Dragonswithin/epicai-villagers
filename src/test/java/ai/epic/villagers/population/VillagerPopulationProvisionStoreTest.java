package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link VillagerPopulationProvisionStore} round trips. */
final class VillagerPopulationProvisionStoreTest {
    @Test
    void roundTripsProvisionsAndStartsEmpty(@TempDir final Path directory) throws Exception {
        final VillagerPopulationProvisionStore store =
            new VillagerPopulationProvisionStore(directory.resolve("provisions.yml"));
        assertTrue(store.load().isEmpty());
        final VillagerPopulationProvision provision = new VillagerPopulationProvision(
            UUID.randomUUID(),
            new VillageBedOwnerKey(UUID.randomUUID(), -3, 70, 12, "baker", "female"),
            VillagerScheduleKind.NIGHT_OWL, "Mabel", 42L
        );

        store.save(List.of(provision));
        final Map<String, VillagerPopulationProvision> loaded = store.load();

        assertEquals(Map.of(provision.bedSlotKey(), provision), loaded);
        assertEquals("Mabel", provision.resident().identityName());
    }
}
