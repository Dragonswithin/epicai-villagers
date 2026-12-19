package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Unit tests for {@link DefaultVillagerResidentService} lookups, village keys, and thread rules. */
@ExtendWith(VillagerTestDatabase.class)
final class DefaultVillagerResidentServiceTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void resolvesProfilesByEveryKeyAndGroupsVillages(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 104, 64, 0, "stone_mason", "female"),
            UUID.randomUUID(), "Opal", VillagerScheduleKind.EARLY_RISER, 1L
        );
        final VillagerResident rhys = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 140, 64, 0, "guard", "male"),
            UUID.randomUUID(), "Rhys", VillagerScheduleKind.NIGHT_GUARD, 2L
        );
        final VillagerResident far = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 400, 64, 0, "farmer", "male"),
            UUID.randomUUID(), "Tam", VillagerScheduleKind.STANDARD, 3L
        );
        roster.put(opal);
        roster.put(rhys);
        roster.put(far);
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final UUID opalEntity = UUID.randomUUID();
        final ActorSnapshot opalBody = VillagerCoreApiFixture.snapshot(
            opal.actorId(), opal.owner().ownerKey(), null, true, opalEntity
        );
        core.actors.register(opalBody);
        core.actors.register(VillagerCoreApiFixture.snapshot(
            ActorId.random(), new OwnerKey("innkeeper-example", "shop"), null, true, UUID.randomUUID()
        ));
        final DefaultVillagerResidentService service = new DefaultVillagerResidentService(
            roster, core.actors, new VillagerResidentProfiles(roster), Optional::empty, () -> true
        );

        final List<VillagerResidentProfile> all = service.residents();
        assertEquals(List.of("Opal", "Rhys", "Tam"), all.stream().map(VillagerResidentProfile::identityName).toList());
        final VillagerResidentProfile opalProfile = all.getFirst();
        assertEquals("Stone Mason", opalProfile.professionDisplayName());
        assertEquals("stone_mason", opalProfile.professionId());
        assertEquals("female", opalProfile.genderId());
        assertEquals(opal.actorId(), opalProfile.actorId());
        assertEquals(opal.owner().ownerKey(), opalProfile.ownerKey());
        assertEquals(opalProfile.villageKey(), all.get(1).villageKey());
        assertTrue(!opalProfile.villageKey().equals(all.get(2).villageKey()));
        assertEquals(List.of("Opal", "Rhys"), service.residentsOf(opalProfile.villageKey()).stream()
            .map(VillagerResidentProfile::identityName).toList());
        assertTrue(service.residentsOf("nowhere").isEmpty());

        assertEquals(opalProfile, service.byActor(opal.actorId()).orElseThrow());
        assertEquals(opalProfile, service.byIdentity(opal.identityId()).orElseThrow());
        assertEquals(opalProfile, service.byEntity(opalEntity).orElseThrow());
        assertEquals(opalProfile, service.byOwnerKey(opal.owner().ownerKey()).orElseThrow());
        assertTrue(service.byActor(ActorId.random()).isEmpty());
        assertTrue(service.byEntity(UUID.randomUUID()).isEmpty());
        assertTrue(service.byOwnerKey(new OwnerKey("innkeeper-example", "shop")).isEmpty());
        assertTrue(service.byOwnerKey(null).isEmpty());

        assertEquals("villagers_runtime_not_started", service.activity(opal.actorId()).code());
        assertEquals("villagers_runtime_not_started", service.policyActivity(opal.actorId()).code());
        assertEquals("villagers_runtime_not_started", service.homeStorage(opal.actorId(), opal.identityId()).code());
        assertEquals(ApiOutcome.NOT_FOUND, service.homeStorage(opal.actorId(), rhys.identityId()).outcome());
        assertEquals(ApiOutcome.INVALID, service.homeStorage(null, opal.identityId()).outcome());
        assertEquals(ApiOutcome.INVALID, service.policyActivity(null).outcome());
        assertEquals("villagers_runtime_not_started", service.village(opalProfile.villageKey()).code());
        assertEquals(ApiOutcome.INVALID, service.village(" ").outcome());
        assertEquals(ApiOutcome.INVALID, service.activity(null).outcome());
    }

    @Test
    void refusesOffThreadCalls(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final DefaultVillagerResidentService service = new DefaultVillagerResidentService(
            roster, new VillagerCoreApiFixture().actors, new VillagerResidentProfiles(roster),
            Optional::empty, () -> false
        );

        assertThrows(IllegalStateException.class, service::residents);
        assertThrows(IllegalStateException.class, () -> service.byIdentity(UUID.randomUUID()));
        assertEquals("server_thread_required", service.activity(ActorId.random()).code());
        assertEquals("server_thread_required", service.policyActivity(ActorId.random()).code());
        assertEquals("server_thread_required", service.wishlist(ActorId.random()).code());
        assertEquals("server_thread_required", service.homeStorage(ActorId.random(), UUID.randomUUID()).code());
        assertEquals("server_thread_required", service.village("village").code());
    }
}
