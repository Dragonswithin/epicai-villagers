package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.api.VillagerResidentEvent;
import ai.epic.villagers.api.VillagerResidentEventKind;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageEvent;
import ai.epic.villagers.api.VillagerVillageEventKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.core.api.WorldPosition;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Unit tests for {@link VillagerResidentEventPublisher}: roster-driven events, hunger events, village alarm and feature events adopted on a later tick, replay and stream isolation. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerResidentEventPublisherTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    @Test
    void publishesRosterTransitionsWithProfilesAndReplaysHistory(final VillagerDatabase database)
        throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final long[] tick = {100L};
        final VillagerResidentEventPublisher publisher = new VillagerResidentEventPublisher(
            new VillagerResidentProfiles(roster), () -> tick[0], () -> Instant.EPOCH, Logger.getLogger("test")
        , database, ()->true);
        roster.attach(publisher);
        final List<VillagerResidentEvent> received = new ArrayList<>();
        final VillagerEventSubscription subscription = publisher.subscribe(received::add);
        final VillagerEventSubscription failing = publisher.subscribe(event -> {
            throw new IllegalStateException("listener failure");
        });
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female");
        final VillagerResident opal = new VillagerResident(
            owner, UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        final VillagerResident pearl = new VillagerResident(
            owner, UUID.randomUUID(), "Pearl", VillagerScheduleKind.NIGHT_OWL, 2L
        );

        roster.put(opal);
        publisher.residentDied(opal, "mob_attack");
        tick[0] = 200L;
        roster.put(pearl);
        roster.remove(owner.bedSlotKey());

        assertEquals(4, received.size());
        assertEquals(List.of(2L, 3L, 4L, 5L), received.stream().map(VillagerResidentEvent::sequence).toList());
        assertEquals(VillagerResidentEventKind.RECORDED, received.get(0).kind());
        assertEquals("Opal", received.get(0).resident().identityName());
        assertEquals(owner.bedSlotKey(), received.get(0).resident().villageKey());
        assertEquals(100L, received.get(0).serverTick());
        assertEquals(VillagerResidentEventKind.DIED, received.get(1).kind());
        assertEquals(opal.identityId(), received.get(1).resident().identityId());
        assertEquals("mob_attack", received.get(1).deathCause().orElseThrow());
        assertTrue(received.get(2).deathCause().isEmpty());
        assertEquals(VillagerResidentEventKind.REPLACED, received.get(2).kind());
        assertEquals("Pearl", received.get(2).resident().identityName());
        assertEquals("Opal", received.get(2).predecessor().orElseThrow().identityName());
        assertEquals(200L, received.get(2).serverTick());
        assertEquals(VillagerResidentEventKind.REMOVED, received.get(3).kind());
        assertEquals(Instant.EPOCH, received.get(3).occurredAt());

        assertEquals(List.of(received.get(2), received.get(3)), publisher.replay(Optional.of(received.get(1).cursor()),10).value().orElseThrow().events());
        final var initial=publisher.replay(Optional.empty(),1).value().orElseThrow();
        assertTrue(initial.events().isEmpty());assertFalse(initial.gaps().isEmpty());
        assertEquals(List.of(received.get(0)), publisher.replay(Optional.of(initial.nextCursor()),1).value().orElseThrow().events());
        assertTrue(publisher.replay(Optional.of(received.getLast().cursor()),10).value().orElseThrow().events().isEmpty());

        subscription.close();
        subscription.close();
        failing.close();
        assertEquals(0, publisher.subscriptionCount());
        roster.put(opal);
        assertEquals(4, received.size());
        assertEquals(5, publisher.replay(Optional.empty(),10).value().orElseThrow().events().size());
    }

    @Test
    void publishesVillageAlarmsAndFeaturesInTheirOwnSequenceAndReplaysThem(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResidentEventPublisher publisher = new VillagerResidentEventPublisher(
            new VillagerResidentProfiles(roster), () -> 7L, () -> Instant.EPOCH, Logger.getLogger("test")
        , database, ()->true);
        final List<VillagerVillageEvent> received = new ArrayList<>();
        final VillagerEventSubscription subscription = publisher.subscribeVillages(received::add);
        publisher.subscribeVillages(event -> {
            throw new IllegalStateException("listener failure");
        });

        publisher.alarm(WORLD_ID+":village-a", true, true);
        publisher.alarm(WORLD_ID+":village-a", false, true);
        final VillagerVillagePlace chest = new VillagerVillagePlace(VillagerVillageFeatureKind.STORAGE,
            new WorldPosition(WORLD_ID, "minecraft:overworld", 1.5D, 64.0D, 2.5D, 0.0F, 0.0F), "a chest", Optional.empty());
        publisher.feature(WORLD_ID+":village-a", chest, true);
        VillagePublicationTicks.until(publisher, () -> received.size() == 3);
        subscription.close();
        publisher.alarm(WORLD_ID+":village-b", true, false);
        VillagePublicationTicks.untilCount(publisher, 4);

        assertEquals(3, received.size());
        assertEquals(VillagerVillageEventKind.FEATURE_ADDED, received.getLast().kind());
        assertEquals(Optional.of(chest), received.getLast().place());
        received.removeLast();
        assertEquals(VillagerVillageEventKind.ALARM_RAISED, received.getFirst().kind());
        assertTrue(received.getFirst().raid());
        assertEquals(VillagerVillageEventKind.ALARM_ENDED, received.getLast().kind());
        assertEquals(false, received.getLast().raid());
        assertEquals(List.of(2L, 3L, 4L, 5L), publisher.replayVillages(Optional.empty(),10).value().orElseThrow().events().stream().map(VillagerVillageEvent::sequence).toList());
        assertTrue(publisher.replay(Optional.empty(),10).value().orElseThrow().events().isEmpty());
        publisher.close();
    }

    @Test
    void historyIsBounded(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResidentEventPublisher publisher = new VillagerResidentEventPublisher(
            new VillagerResidentProfiles(roster), () -> 1L, Instant::now, Logger.getLogger("test")
        , database, ()->true);
        final VillagerResident resident = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female"),
            UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        for (int index = 0; index <= VillagerResidentEventPublisher.REPLAY_EVENT_CAPACITY; index++) {
            publisher.residentDied(resident, "lava");
        }

        final var page=publisher.replay(Optional.empty(),256).value().orElseThrow();
        final List<VillagerResidentEvent> retained = page.events();
        assertEquals(VillagerResidentEventPublisher.REPLAY_EVENT_CAPACITY, retained.size());
        assertEquals(3L, retained.getFirst().sequence());assertFalse(page.gaps().isEmpty());
    }

    @Test
    void publishesAResidentsHungerAndRefusesAnyOtherKindThere(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResidentEventPublisher publisher = new VillagerResidentEventPublisher(
            new VillagerResidentProfiles(roster), () -> 7L, () -> Instant.EPOCH, Logger.getLogger("test")
        , database, ()->true);
        final List<VillagerResidentEvent> received = new ArrayList<>();
        publisher.subscribe(received::add);
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female"), UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        roster.put(opal);

        publisher.hunger(opal, VillagerResidentEventKind.STARVING);
        publisher.hunger(opal, VillagerResidentEventKind.AT_THE_EDGE);
        publisher.hunger(opal, VillagerResidentEventKind.FED);

        assertEquals(List.of(VillagerResidentEventKind.STARVING, VillagerResidentEventKind.AT_THE_EDGE, VillagerResidentEventKind.FED),
            received.stream().map(VillagerResidentEvent::kind).toList());
        assertTrue(received.stream().allMatch(event -> event.predecessor().isEmpty() && event.deathCause().isEmpty()));
        assertEquals("Opal", received.getLast().resident().identityName());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> publisher.hunger(opal, VillagerResidentEventKind.DIED));
    }

    @Test
    void restartReplaysExactHistoricalRecipientsWithoutLookingUpTodaysReplacement(final VillagerDatabase database) throws Exception {
        final var roster=VillagerResidentRoster.load(database);
        final var subject=new VillagerResident(new VillageBedOwnerKey(WORLD_ID,4,64,0,"farmer","female"),UUID.randomUUID(),"Subject",VillagerScheduleKind.STANDARD,1);
        final var witness=new VillagerResident(new VillageBedOwnerKey(WORLD_ID,6,64,0,"farmer","male"),UUID.randomUUID(),"Old",VillagerScheduleKind.STANDARD,1);
        roster.put(subject);roster.put(witness);final var profiles=new VillagerResidentProfiles(roster);
        final var publisher=new VillagerResidentEventPublisher(profiles,()->12L,()->Instant.ofEpochMilli(100),Logger.getLogger("test"),database,()->true);
        publisher.membership(profile->Optional.of(profiles.all().stream().map(member->new ai.epic.villagers.api.VillagerEventWitness(member.actorId(),member.identityId())).toList()));
        publisher.residentDied(subject,"spear");
        final var original=publisher.replay(Optional.empty(),256).value().orElseThrow().events().getFirst();publisher.close();
        final var replacement=new VillagerResident(witness.owner(),UUID.randomUUID(),"New",VillagerScheduleKind.STANDARD,200);
        roster.put(replacement);
        final var restarted=new VillagerResidentEventPublisher(profiles,()->50L,Instant::now,Logger.getLogger("test"),database,()->true);
        final var restored=restarted.replay(Optional.empty(),256).value().orElseThrow().events().getFirst();
        assertEquals(original,restored);
        assertEquals(List.of(new ai.epic.villagers.api.VillagerEventWitness(witness.owner().actorId(),witness.identityId())),restored.villageMembers().orElseThrow());
        assertNotEquals(replacement.identityId(),restored.villageMembers().orElseThrow().getFirst().characterId());
        assertEquals(original.eventId(),restored.eventId());assertEquals(original.cursor(),restored.cursor());
    }

    @Test
    void failedPersistenceDoesNotPublishOrAdvanceAndRecoveryReportsOnlyAnExplicitGap(final VillagerDatabase database) throws Exception {
        final var roster=VillagerResidentRoster.load(database);final var profiles=new VillagerResidentProfiles(roster);
        final var publisher=new VillagerResidentEventPublisher(profiles,()->1L,Instant::now,Logger.getLogger("test"),database,()->true);
        final var resident=new VillagerResident(new VillageBedOwnerKey(WORLD_ID,4,64,0,"farmer","female"),UUID.randomUUID(),"Current",VillagerScheduleKind.STANDARD,1);
        final var before=publisher.replay(Optional.empty(),256).value().orElseThrow();
        final List<VillagerResidentEvent> live=new ArrayList<>();publisher.subscribe(live::add);
        database.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_event BEFORE INSERT ON resident_event_journal BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        publisher.residentDied(resident,"lava");assertTrue(live.isEmpty());
        assertEquals(ai.epic.core.api.ApiOutcome.UNAVAILABLE,publisher.replay(Optional.of(before.nextCursor()),256).outcome());
        database.write(c->{try(var sql=c.createStatement()){sql.execute("DROP TRIGGER refuse_event");}});
        publisher.maintenance();
        final var after=publisher.replay(Optional.of(before.nextCursor()),256).value().orElseThrow();
        assertTrue(after.events().isEmpty());assertTrue(after.gaps().contains(ai.epic.villagers.api.VillagerResidentReplay.Gap.APPEND_UNCONFIRMED));
        final var next=new VillagerResident(resident.owner(),UUID.randomUUID(),"Other",VillagerScheduleKind.STANDARD,2);
        publisher.residentRecorded(next);assertEquals(1,live.size());assertEquals(VillagerResidentEventKind.RECORDED,live.getFirst().kind());
        assertTrue(publisher.replay(Optional.of(after.nextCursor()),256).value().orElseThrow().gaps().isEmpty());
    }

    @Test
    void corruptEvidenceIsUnavailableAndMissingMembershipNeverBecomesCurrentRosterWitnesses(final VillagerDatabase database) throws Exception {
        final var roster=VillagerResidentRoster.load(database);
        final var publisher=new VillagerResidentEventPublisher(new VillagerResidentProfiles(roster),()->1L,Instant::now,Logger.getLogger("test"),database,()->true);
        publisher.membership(profile->{throw new IllegalStateException("membership not certified");});
        final var resident=new VillagerResident(new VillageBedOwnerKey(WORLD_ID,4,64,0,"farmer","female"),UUID.randomUUID(),"Current",VillagerScheduleKind.STANDARD,1);
        publisher.residentDied(resident,"spear");
        assertTrue(publisher.replay(Optional.empty(),256).value().orElseThrow().events().getFirst().villageMembers().isEmpty());
        database.write(c->{try(var sql=c.createStatement()){sql.execute("UPDATE resident_event_journal SET payload=X'0102'");}});
        assertEquals(ai.epic.core.api.ApiOutcome.UNAVAILABLE,publisher.replay(Optional.empty(),256).outcome());
    }

    @Test
    void offThreadReplayIsRefusedWithoutReadingOrAlteringTheJournal(final VillagerDatabase database) throws Exception {
        final var roster=VillagerResidentRoster.load(database);
        final var publisher=new VillagerResidentEventPublisher(new VillagerResidentProfiles(roster),()->1L,Instant::now,Logger.getLogger("test"),database,()->false);
        assertEquals("server_thread_required",publisher.replay(Optional.empty(),256).code());
    }
}
