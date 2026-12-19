package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerRelationsService;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerRelationsStore;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link DefaultVillagerRelationsService} and {@link VillagerRelationsStore} (Villagers API 3.3): only the
 * holder sets them, for a recorded character and recorded friends, never itself; the record keeps its bounds; a set
 * survives a reload, which drops characters and friends no longer in the roster; NONE clears it; a retired character is
 * forgotten.
 */
@ExtendWith(VillagerTestDatabase.class)
final class DefaultVillagerRelationsServiceTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void setsReadsKeepsAndClearsACharactersFriendsAndPastimes(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident opal = resident(4, "Opal");
        final VillagerResident rhys = resident(6, "Rhys");
        roster.put(opal);
        roster.put(rhys);
        final VillagerRelationsStore store = new VillagerRelationsStore(database);
        store.load(Set.of(opal.identityId(), rhys.identityId()));
        final DefaultVillagerRelationsService service = new DefaultVillagerRelationsService(store, roster, () -> true, Logger.getLogger("test"));
        final VillagerRelations wanted = VillagerRelations.of(List.of(rhys.identityId()), List.of(VillagerPastime.FISHING, VillagerPastime.WALKING_OUT));

        assertEquals(VillagerRelations.NONE, service.get(opal.identityId()).value().orElseThrow());
        assertEquals("holder_not_allowed", service.set(new PluginKey("other-plugin"), opal.identityId(), wanted).code());
        assertEquals("resident_not_found", service.set(VillagerRelationsService.HOLDER, UUID.randomUUID(), wanted).code());
        assertEquals("friend_is_self", service.set(VillagerRelationsService.HOLDER, opal.identityId(),
            VillagerRelations.of(List.of(opal.identityId()), List.of())).code());
        assertEquals("friend_not_found", service.set(VillagerRelationsService.HOLDER, opal.identityId(),
            VillagerRelations.of(List.of(UUID.randomUUID()), List.of())).code());
        assertThrows(IllegalArgumentException.class, () -> VillagerRelations.of(
            List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()), List.of()));
        assertThrows(IllegalArgumentException.class, () -> VillagerRelations.of(List.of(),
            List.of(VillagerPastime.FISHING, VillagerPastime.GARDENING, VillagerPastime.WALKING_OUT)));

        assertEquals(wanted, service.set(VillagerRelationsService.HOLDER, opal.identityId(), wanted).value().orElseThrow());
        final VillagerRelationsStore reloaded = new VillagerRelationsStore(database);
        reloaded.load(Set.of(opal.identityId(), rhys.identityId()));
        assertEquals(wanted, reloaded.of(opal.identityId()));
        final VillagerRelationsStore withoutRhys = new VillagerRelationsStore(database);
        withoutRhys.load(Set.of(opal.identityId()));
        assertEquals(List.of(), withoutRhys.of(opal.identityId()).friends(), "a friend no longer recorded is dropped");

        assertEquals(VillagerRelations.NONE, service.set(VillagerRelationsService.HOLDER, opal.identityId(), VillagerRelations.NONE)
            .value().orElseThrow());
        service.set(VillagerRelationsService.HOLDER, opal.identityId(), wanted);
        store.forget(opal.identityId());
        final VillagerRelationsStore afterRetirement = new VillagerRelationsStore(database);
        afterRetirement.load(Set.of(opal.identityId(), rhys.identityId()));
        assertTrue(afterRetirement.of(opal.identityId()).empty(), "a retired character's set is gone");
        assertEquals("server_thread_required", new DefaultVillagerRelationsService(store, roster, () -> false, Logger.getLogger("test"))
            .get(opal.identityId()).code());
    }

    @Test
    void keepsWhomACharacterLikesAndDislikes(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident opal = resident(4, "Opal");
        final VillagerResident rhys = resident(6, "Rhys");
        roster.put(opal);
        roster.put(rhys);
        final VillagerRelationsStore store = new VillagerRelationsStore(database);
        store.load(Set.of(opal.identityId(), rhys.identityId()));
        final DefaultVillagerRelationsService service = new DefaultVillagerRelationsService(store, roster, () -> true, Logger.getLogger("test"));
        final UUID player = UUID.randomUUID();
        final ai.epic.villagers.api.VillagerStanding standing = new ai.epic.villagers.api.VillagerStanding(
            Set.of(), Set.of(rhys.identityId()), Set.of(player), Set.of());
        final VillagerRelations wanted = VillagerRelations.of(List.of(), List.of(), standing);

        assertEquals("standing_is_self", service.set(VillagerRelationsService.HOLDER, opal.identityId(), VillagerRelations.of(List.of(), List.of(),
            new ai.epic.villagers.api.VillagerStanding(Set.of(opal.identityId()), Set.of(), Set.of(), Set.of()))).code());
        assertEquals("friend_disliked", service.set(VillagerRelationsService.HOLDER, opal.identityId(),
            VillagerRelations.of(List.of(rhys.identityId()), List.of(), standing)).code());
        assertThrows(IllegalArgumentException.class,
            () -> new ai.epic.villagers.api.VillagerStanding(Set.of(), Set.of(), Set.of(player), Set.of(player)), "liked and disliked at once");

        assertEquals(wanted, service.set(VillagerRelationsService.HOLDER, opal.identityId(), wanted).value().orElseThrow());
        final VillagerRelationsStore reloaded = new VillagerRelationsStore(database);
        reloaded.load(Set.of(opal.identityId(), rhys.identityId()));
        assertEquals(wanted, reloaded.of(opal.identityId()), "kept across a restart");
        store.forget(opal.identityId());
        final VillagerRelationsStore afterRetirement = new VillagerRelationsStore(database);
        afterRetirement.load(Set.of(opal.identityId(), rhys.identityId()));
        assertTrue(afterRetirement.of(opal.identityId()).empty(), "forgotten with the character");
    }

    private static VillagerResident resident(final int x, final String name) {
        return new VillagerResident(new VillageBedOwnerKey(WORLD_ID, x, 64, 0, "baker", "female"), UUID.randomUUID(), name,
            VillagerScheduleKind.STANDARD, 1L);
    }

    @Test
    void actualMetCompletenessSurvivesRestartAndUnknownIsDistinctFromAnEmptyCompleteSet(final VillagerDatabase database) throws Exception {
        final UUID identity=UUID.randomUUID(),player=UUID.randomUUID();
        final var store=new VillagerRelationsStore(database);
        final var complete=VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of(player)));
        store.set(identity,complete,VillagerRelationsService.HOLDER);
        final var loaded=new VillagerRelationsStore(database);loaded.load(Set.of(identity));
        assertEquals(complete,loaded.of(identity));
        final var noMeetings=VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of()));
        assertTrue(!noMeetings.empty(),"complete empty is a stored certificate, not UNKNOWN");
        store.set(identity,noMeetings,VillagerRelationsService.HOLDER);
        loaded.load(Set.of(identity));assertEquals(Optional.of(Set.of()),loaded.of(identity).metPlayers());
        store.set(identity,VillagerRelations.NONE,VillagerRelationsService.HOLDER);
        loaded.load(Set.of(identity));assertEquals(Optional.empty(),loaded.of(identity).metPlayers());
        store.set(identity,complete,VillagerRelationsService.HOLDER);store.forget(identity);
        loaded.load(Set.of(identity));assertEquals(VillagerRelations.NONE,loaded.of(identity));
    }

    @Test
    void malformedAndOversizedRecognitionCannotBecomeATruncatedStrangerCertificate(final VillagerDatabase database) throws Exception {
        final UUID identity=UUID.randomUUID();final var store=new VillagerRelationsStore(database);
        store.set(identity,VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of(UUID.randomUUID()))),VillagerRelationsService.HOLDER);
        database.write(c->{try(var update=c.prepareStatement("UPDATE relation_met_players SET players='not-a-uuid'")){update.executeUpdate();}});
        final var loaded=new VillagerRelationsStore(database);loaded.load(Set.of(identity));
        assertEquals(Optional.empty(),loaded.of(identity).metPlayers());
        final Set<UUID> tooMany=new java.util.HashSet<>();for(int i=0;i<65;i++){tooMany.add(UUID.randomUUID());}
        assertThrows(IllegalArgumentException.class,()->VillagerRelations.NONE.withMetPlayers(Optional.of(tooMany)));
    }

    @Test
    void failedRecognitionReplacementRollsBackTheWholeSetAndMemory(final VillagerDatabase database) throws Exception {
        final UUID identity=UUID.randomUUID(),player=UUID.randomUUID();final var store=new VillagerRelationsStore(database);
        final var old=VillagerRelations.of(List.of(),List.of(VillagerPastime.FISHING)).withMetPlayers(Optional.of(Set.of(player)));
        store.set(identity,old,VillagerRelationsService.HOLDER);
        database.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_recognition BEFORE DELETE ON relation_met_players BEGIN SELECT RAISE(FAIL,'injected recognition write failure'); END");}});
        assertThrows(java.io.IOException.class,()->store.set(identity,VillagerRelations.NONE,VillagerRelationsService.HOLDER));
        assertEquals(old.withMetPlayers(Optional.empty()),store.of(identity),"old friends/pastimes stay, but stale complete absence cannot remain effective after a failed invalidation");
        final var loaded=new VillagerRelationsStore(database);loaded.load(Set.of(identity));assertEquals(old,loaded.of(identity),"disk transaction rolled back; runtime incarnation coverage is independently unknown after restart");
        database.write(c->{try(var sql=c.createStatement()){sql.execute("DROP TRIGGER refuse_recognition");}});
        store.set(identity,VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of(player))),VillagerRelationsService.HOLDER);
        assertEquals(Optional.of(Set.of(player)),store.of(identity).metPlayers(),"a later successful whole replacement restores evidence");
    }
}
