package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Unit tests for {@link VillagerReplacementDebtStore} round trips. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerReplacementDebtStoreTest {
    @Test
    void roundTripsDebtsIncludingTheProvisioningBoundary(final VillagerDatabase database) throws Exception {
        final VillagerReplacementDebtStore store = new VillagerReplacementDebtStore(database);
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(),
            new VillageBedOwnerKey(UUID.randomUUID(), 1, 64, 1, "guard", "male"),
            VillagerScheduleKind.DAY_GUARD, "Rhys", "Owen", 10L, 70L, false
        ).beginProvisioning();

        store.save(List.of(debt));

        final VillagerReplacementDebt loaded = store.load().get(debt.bedSlotKey());
        assertEquals(debt, loaded);
        assertTrue(loaded.provisioningStarted());
        assertEquals("Owen", loaded.resident(99L).identityName());
    }
}
