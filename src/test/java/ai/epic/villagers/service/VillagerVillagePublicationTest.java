package ai.epic.villagers.service;

import ai.epic.core.api.*;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import ai.epic.villagers.population.*;
import ai.epic.villagers.storage.*;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that village events retain their original witnesses, order and cursor through the
 * background journal write, server-thread adoption, and a fresh publisher opening the database.
 * The SQLite fixtures exercise writer contention, failed appends and unreadable payloads.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillagePublicationTest {
    final UUID world=UUID.randomUUID();
    final Instant at=Instant.ofEpochSecond(123,456789);
    VillagerResident resident(int x,String name){return new VillagerResident(new VillageBedOwnerKey(world,x,64,0,"guard","male"),UUID.randomUUID(),name,VillagerScheduleKind.DAY_GUARD,1);}
    VillagerResidentEventPublisher publisher(VillagerDatabase db,VillagerResidentRoster roster){return new VillagerResidentEventPublisher(new VillagerResidentProfiles(roster),()->33,()->at,Logger.getLogger("test"),db,()->true);}

    @Test void historicalKillerAndMembersSurviveReplacementAndCleanRestart(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var killer=resident(0,"Original");var witness=resident(4,"Witness");roster.put(killer);roster.put(witness);
        var profiles=new VillagerResidentProfiles(roster);String village=profiles.of(killer).villageKey();
        var publisher=publisher(db,roster);var member=new VillagerEventWitness(witness.actorId(),witness.identityId());
        publisher.membership(key->Optional.of(List.of(member)));
        publisher.kill(village,new VillagerKill(killer.identityId(),"minecraft:zombie",world,1,64,2));
        VillagePublicationTicks.untilCount(publisher, 1);
        var original=publisher.replayVillages(Optional.empty(),256).value().orElseThrow().events().getFirst();
        assertEquals(killer.identityId(),original.killerProfile().orElseThrow().identityId());assertEquals("Original",original.killerProfile().orElseThrow().identityName());
        assertEquals(List.of(member),original.villageMembers().orElseThrow());assertEquals(at,original.occurredAt());
        publisher.close();
        var replacement=new VillagerResident(killer.owner(),UUID.randomUUID(),"Successor",killer.scheduleKind(),2);roster.put(replacement);roster.remove(witness.bedSlotKey());
        var restarted=publisher(db,roster);var replayed=restarted.replayVillages(Optional.empty(),256).value().orElseThrow().events().getFirst();
        assertEquals(original,replayed);assertEquals(original.cursor(),replayed.cursor());
        restarted.kill(village,new VillagerKill(killer.identityId(),"minecraft:skeleton",world,1,64,2));
        VillagePublicationTicks.untilCount(restarted, 2);
        var oldIdentityEvent=restarted.replayVillages(Optional.of(original.cursor()),256).value().orElseThrow().events().getFirst();
        assertTrue(oldIdentityEvent.killerProfile().isEmpty(),"same actor slot's new character is never substituted");
        assertTrue(oldIdentityEvent.villageMembers().isEmpty(),"unknown never reconstructed from current roster");
        restarted.close();
    }

    @Test void missingMembershipIsDistinctFromKnownEmptyMembership(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var publisher=publisher(db,roster);String village=world+":1:64:2";
        publisher.alarm(village,true,false);
        publisher.membership(key->Optional.of(List.of()));publisher.alarm(village,false,false);
        VillagePublicationTicks.untilCount(publisher, 2);
        var events=publisher.replayVillages(Optional.empty(),256).value().orElseThrow().events();
        assertTrue(events.getFirst().villageMembers().isEmpty());assertEquals(Optional.of(List.of()),events.getLast().villageMembers());
        publisher.close();
    }

    @Test void failedVillageAppendPublishesNothingAdvancesNothingAndCannotPoisonResidentStream(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var publisher=publisher(db,roster);String village=world+":1:64:2";
        var before=publisher.replayVillages(Optional.empty(),256).value().orElseThrow();var live=new ArrayList<VillagerVillageEvent>();publisher.subscribeVillages(live::add);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + VillageJournalStorage.pathFor(db));
             var sql = connection.createStatement()) {
            sql.execute("CREATE TRIGGER refuse_village BEFORE INSERT ON village_event_journal BEGIN SELECT RAISE(FAIL,'injected'); END");
            publisher.alarm(village, true, true);
            assertTrue(live.isEmpty());
            publisher.residentRecorded(resident(10, "Still works"));
            assertEquals(1, publisher.replay(Optional.empty(), 256).value().orElseThrow().events().size());
            VillagePublicationTicks.until(publisher, () -> publisher.replayVillages(Optional.of(before.nextCursor()), 256)
                .value().map(page -> page.gaps().contains(VillagerVillageReplay.Gap.APPEND_UNCONFIRMED)).orElse(false));
            sql.execute("DROP TRIGGER refuse_village");
        }
        var recovered = publisher.replayVillages(Optional.of(before.nextCursor()), 256).value().orElseThrow();
        assertTrue(recovered.events().isEmpty());
        assertTrue(live.isEmpty());
        publisher.alarm(village, false, false);
        VillagePublicationTicks.until(publisher, () -> live.size() == 1);
        assertEquals(VillagerVillageEventKind.ALARM_ENDED, live.getFirst().kind());
        publisher.close();
    }

    @Test void corruptVillagePayloadCannotReturnAPageOrAdvanceACursor(VillagerDatabase db)throws Exception {
        var roster = VillagerResidentRoster.load(db);
        var publisher = publisher(db, roster);
        publisher.alarm(world + ":1:64:2", true, false);
        VillagePublicationTicks.untilCount(publisher, 1);
        publisher.close();
        db.write(c -> {
            try (var sql = c.createStatement()) {
                assertEquals(1, sql.executeUpdate("UPDATE village_event_journal SET payload=X'0102'"));
            }
        });
        var restarted = publisher(db, roster);
        try {
            assertEquals(ApiOutcome.UNAVAILABLE, restarted.replayVillages(Optional.empty(), 256).outcome());
        } finally {
            restarted.close();
        }
    }

    @Test void closeDrainsTheBoundedVillageQueueAndPersistsAnExplicitOverflowGap(VillagerDatabase db) throws Exception {
        var roster = VillagerResidentRoster.load(db);
        var publisher = publisher(db, roster);
        String village = world + ":1:64:2";
        int capacity = VillagerEventService.VILLAGE_REPLAY_EVENT_CAPACITY;
        var before = publisher.replayVillages(Optional.empty(), capacity).value().orElseThrow();
        for (int index = 0; index < capacity; index++) {
            publisher.alarm(village, true, false);
        }
        publisher.named(village, Optional.of("Overflow"));
        publisher.close();

        var restarted = publisher(db, roster);
        try {
            var page = restarted.replayVillages(Optional.of(before.nextCursor()), capacity).value().orElseThrow();
            assertEquals(before.sourceId(), page.sourceId());
            assertEquals(before.highWater() + capacity + 1L, page.highWater());
            assertEquals(page.highWater(), page.nextCursor().sequence());
            assertEquals(capacity - 1, page.events().size());
            assertTrue(page.events().stream().allMatch(event -> event.kind() == VillagerVillageEventKind.ALARM_RAISED));
            var lastAlarm = page.events().getLast().cursor();
            var overflow = restarted.replayVillages(Optional.of(lastAlarm), 1).value().orElseThrow();
            assertEquals(Set.of(VillagerVillageReplay.Gap.APPEND_UNCONFIRMED), overflow.gaps());
            assertTrue(overflow.events().isEmpty());
            assertEquals(lastAlarm.sequence() + 1, overflow.nextCursor().sequence());
        } finally {
            restarted.close();
        }
    }

    @Test void journalWriterReservesItsWriteBeforeReadingTheCurrentSequence(VillagerDatabase db) throws Exception {
        try (var storage = VillageJournalStorage.open(db);
             var contender = DriverManager.getConnection("jdbc:sqlite:" + VillageJournalStorage.pathFor(db));
             var attempt = contender.createStatement()) {
            attempt.execute("PRAGMA busy_timeout=0");
            storage.writer().writeDurable(connection -> {
                try (var read = connection.createStatement();
                     var state = read.executeQuery("SELECT COUNT(*) FROM village_event_journal_state")) {
                    assertTrue(state.next());
                }
                var busy = assertThrows(java.sql.SQLException.class, () -> attempt.execute("BEGIN IMMEDIATE"));
                assertEquals(5, busy.getErrorCode(), "the sidecar already holds SQLite's writer reservation");
            });
            // Committing the first transaction releases its reservation for another writer.
            attempt.execute("BEGIN IMMEDIATE");
            attempt.execute("ROLLBACK");
        }
    }

    @Test void blockedVillageWriterLeavesGameplayWritableAndDeliversInOrderOnTheTick(VillagerDatabase db) throws Exception {
        var resident = resident(5, "Pearl");
        var roster = VillagerResidentRoster.load(db);
        var publisher = publisher(db, roster);
        try {
            String village = world + ":1:64:2";
            var events = new ArrayList<VillagerVillageEvent>();
            var callers = new ArrayList<Thread>();
            publisher.subscribeVillages(event -> {
                callers.add(Thread.currentThread());
                events.add(event);
            });
            var before = publisher.replayVillages(Optional.empty(), 256).value().orElseThrow();
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + VillageJournalStorage.pathFor(db));
                 var lock = connection.createStatement()) {
                lock.execute("BEGIN IMMEDIATE");
                publisher.alarm(village, true, true);
                publisher.alarm(village, false, false);
                publisher.maintenance();
                roster.put(resident);
                assertTrue(VillagerResidentRoster.load(db).all().contains(resident));
                assertTrue(events.isEmpty());
                var held = publisher.replayVillages(Optional.of(before.nextCursor()), 256).value().orElseThrow();
                assertEquals(before.nextCursor(), held.nextCursor());
                assertTrue(held.events().isEmpty());
                lock.execute("ROLLBACK");
            }
            VillagePublicationTicks.until(publisher, () -> events.size() == 2);
            assertEquals(List.of(VillagerVillageEventKind.ALARM_RAISED, VillagerVillageEventKind.ALARM_ENDED),
                events.stream().map(VillagerVillageEvent::kind).toList());
            assertEquals(List.of(Thread.currentThread(), Thread.currentThread()), callers);
            var after = publisher.replayVillages(Optional.of(before.nextCursor()), 256).value().orElseThrow();
            assertEquals(events, after.events());
            assertEquals(events.getLast().cursor(), after.nextCursor());
        } finally {
            publisher.close();
        }
    }

    @Test void offThreadAndInvalidCursorsRefuseWithoutChangingConfirmedState(VillagerDatabase db)throws Exception {
        var profiles=new VillagerResidentProfiles(VillagerResidentRoster.load(db));boolean[] main={true};
        var publisher=new VillagerResidentEventPublisher(profiles,()->1,()->at,Logger.getLogger("test"),db,()->main[0]);
        var before=publisher.replayVillages(Optional.empty(),256).value().orElseThrow();
        assertEquals(ApiOutcome.INVALID,publisher.replayVillages(Optional.of(new VillagerEventCursor(before.sourceId(),999)),256).outcome());
        main[0]=false;assertEquals("server_thread_required",publisher.replayVillages(Optional.empty(),256).code());
        main[0]=true;assertEquals(before,publisher.replayVillages(Optional.empty(),256).value().orElseThrow());publisher.close();
    }

    @Test void duplicateOrFailedMembershipStaysUnknownWithoutGuessingFromRoster(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var resident=resident(2,"Resident");roster.put(resident);
        String village=new VillagerResidentProfiles(roster).of(resident).villageKey();var publisher=publisher(db,roster);
        var member=new VillagerEventWitness(resident.actorId(),resident.identityId());
        publisher.membership(key->Optional.of(List.of(member,member)));publisher.alarm(village,true,false);
        publisher.membership(key->{throw new IllegalStateException("membership read failed");});publisher.alarm(village,false,false);
        VillagePublicationTicks.untilCount(publisher, 2);
        assertTrue(publisher.replayVillages(Optional.empty(),256).value().orElseThrow().events().stream().allMatch(e->e.villageMembers().isEmpty()));
        publisher.close();
    }

    @Test void aForeignKillerCannotBeSubstitutedIntoTheTypedPublication(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var killer=resident(2,"Killer");var stranger=resident(4,"Other");roster.put(killer);roster.put(stranger);
        var profiles=new VillagerResidentProfiles(roster);String village=profiles.of(killer).villageKey();
        assertThrows(IllegalArgumentException.class,()->new VillagerVillageEvent(2,UUID.randomUUID(),UUID.randomUUID(),world,
            VillagerVillageEventKind.HOSTILE_KILLED,village,false,Optional.empty(),33,at,Optional.empty(),Optional.empty(),
            Optional.of(new VillagerKill(killer.identityId(),"minecraft:zombie",world,1,64,2)),Optional.empty(),Optional.of(profiles.of(stranger))));
    }

    @Test void codecRetainsEveryExistingVillagePayloadAndRejectsMalformedSuffix(VillagerDatabase db)throws Exception {
        var roster=VillagerResidentRoster.load(db);var resident=resident(1,"Killer");roster.put(resident);var killer=new VillagerResidentProfiles(roster).of(resident);
        String village=killer.villageKey();var member=new VillagerEventWitness(resident.actorId(),resident.identityId());
        var place=new VillagerVillagePlace(VillagerVillageFeatureKind.STORAGE,new WorldPosition(world,"minecraft:overworld",1.5,64,2.5,12,5),"a chest",Optional.empty());
        var visit=new VillagerVisit(VillagerVisitId.random(),new VillagerEncounterParty(resident.actorId(),resident.identityId()),village,village,VillagerVisitState.HOME,
            List.of(new ExchangeLine(new ItemKey("minecraft:dirt"),7)),List.of(new ItemKey("minecraft:stick")),3,Optional.of(8L),Optional.of(12L),Optional.of("returned"));
        for(var kind:VillagerVillageEventKind.values()) {
            boolean feature=kind==VillagerVillageEventKind.FEATURE_ADDED||kind==VillagerVillageEventKind.FEATURE_LOST;
            boolean visitor=kind==VillagerVillageEventKind.VISITOR_ARRIVED||kind==VillagerVillageEventKind.VISITOR_LEFT;
            boolean kill=kind==VillagerVillageEventKind.HOSTILE_KILLED;
            var event=new VillagerVillageEvent(2,UUID.randomUUID(),UUID.randomUUID(),world,kind,village,kind==VillagerVillageEventKind.ALARM_RAISED,
                feature?Optional.of(place):Optional.empty(),33,at,kind==VillagerVillageEventKind.NAMED?Optional.of("Old Name"):Optional.empty(),visitor?Optional.of(visit):Optional.empty(),
                kill?Optional.of(new VillagerKill(resident.identityId(),"minecraft:zombie",world,1,64,2)):Optional.empty(),Optional.of(List.of(member)),kill?Optional.of(killer):Optional.empty());
            byte[] encoded=VillagerVillageEventCodec.encode(event);assertEquals(event,VillagerVillageEventCodec.decode(encoded));
            assertThrows(IOException.class,()->VillagerVillageEventCodec.decode(Arrays.copyOf(encoded,encoded.length+1)));
        }
    }
}
