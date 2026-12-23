package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Unit tests for {@link VillagerResidentRoster} persistence, lookups, and observer notifications. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerResidentRosterTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void persistsResidentsAndReloadsThem(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident farmer = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female"),
            UUID.fromString("4c55a629-b996-480c-a891-e5a9ec2e5496"),
            "Opal",
            VillagerScheduleKind.EARLY_RISER,
            1_000L
        );

        roster.put(farmer);
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 8, 64, 0, "guard", "male"),
            UUID.randomUUID(), "Rhys", VillagerScheduleKind.NIGHT_GUARD, 2_000L
        ));

        final VillagerResidentRoster reloaded = VillagerResidentRoster.load(database);
        assertEquals(2, reloaded.size());
        assertEquals(farmer, reloaded.byBedSlot(farmer.bedSlotKey()).orElseThrow());
        assertEquals(Set.of("Opal", "Rhys"), reloaded.identityNames());
        assertEquals(List.of(farmer), reloaded.named("oPaL"), "found by name in any case, as an operator types it");
        assertTrue(reloaded.named("Opa").isEmpty(), "a part of a name is not one");
        assertTrue(reloaded.byOwner(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "male")
        ).isEmpty());

        reloaded.remove(farmer.bedSlotKey());
        assertEquals(1, VillagerResidentRoster.load(database).size());
    }

    @Test
    void tellsTheObserverAboutRecordedReplacedAndRemovedRowsOnly(final VillagerDatabase database)
        throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final List<String> observed = new ArrayList<>();
        roster.attach(new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident resident) {
                observed.add("recorded:" + resident.identityName());
            }

            @Override
            public void residentDied(final VillagerResident resident, final String cause) {
                observed.add("died:" + resident.identityName());
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
                observed.add("replaced:" + previous.identityName() + ">" + replacement.identityName());
            }

            @Override
            public void residentRemoved(final VillagerResident resident) {
                observed.add("removed:" + resident.identityName());
            }
        });
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female");
        final VillagerResident opal = new VillagerResident(
            owner, UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );

        roster.put(opal);
        roster.put(new VillagerResident(owner, opal.identityId(), "Opal", VillagerScheduleKind.NIGHT_OWL, 2L));
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Pearl", VillagerScheduleKind.STANDARD, 3L));
        roster.remove(owner.bedSlotKey());
        roster.remove(owner.bedSlotKey());

        assertEquals(List.of("recorded:Opal", "replaced:Opal>Pearl", "removed:Pearl"), observed);
        assertThrows(IllegalStateException.class, () -> roster.attach(VillagerResidentObserver.NONE));
    }
}
