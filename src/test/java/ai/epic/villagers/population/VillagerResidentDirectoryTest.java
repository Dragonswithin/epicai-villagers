package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerResidentDirectory}: actor lookups and the mannequin provider key. */
final class VillagerResidentDirectoryTest {
    @Test
    void resolvesResidentsByActorUntilTheNextRefresh() {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            VillagerCoreApiFixture.WORLD_ID, 1, 64, 1, "baker", "female"
        );
        final VillagerResident resident = new VillagerResident(
            owner, UUID.randomUUID(), "Mabel", VillagerScheduleKind.STANDARD, 0L
        );
        final UUID entityId = UUID.randomUUID();
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();

        directory.refresh(List.of(new VillagerResidentDirectory.LiveResident(
            resident,
            VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, true, entityId)
        )));

        assertEquals(resident, directory.residentForActor(owner.actorId()).orElseThrow());
        assertEquals(List.of(resident), directory.residents());
        assertEquals(entityId, VillagerResidentDirectory.providerEntityId(
            VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, true, entityId)
        ).orElseThrow());
        directory.refresh(List.of());
        assertTrue(directory.residentForActor(owner.actorId()).isEmpty());
    }
}
