package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.*;
import ai.epic.core.api.trade.*;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.*;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlayerRecognitionTest {
    final VillagerResidentView view=VillagerResidentViews.view(new VillagerWorldFixture(),1,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    VillagerResident current=new VillagerResident(view.resident().owner(),UUID.randomUUID(),"Current",VillagerScheduleKind.STANDARD,200);
    final long[] clock={100};
    final UUID player=UUID.randomUUID();
    final Map<ExchangeRequestId,CompletedTradeRecord> trades=new HashMap<>();
    VillagerPlayerRecognition recognition(VillagerDatabase db) {
        return new VillagerPlayerRecognition(db,actor->actor.equals(view.actorId()) ? Optional.of(current) : Optional.empty(),id->Optional.ofNullable(trades.get(id)),()->clock[0],Logger.getLogger("test"));
    }
    CoreEvent interaction(long time,ActorId actor,CoreEventDetail.InteractionAction action) {
        return new CoreEvent(1,CoreEventKind.INTERACTION,Optional.of(actor),Optional.of(player.toString()),"player_contact",1,
            Instant.ofEpochMilli(time),Optional.of(new CoreEventDetail.PlayerInteraction(player,action)),UUID.randomUUID());
    }
    @Test void actualUnnamedUseAndAttackAreRecognisedWithoutAConsumerOrAnyName(VillagerDatabase db) {
        final var own=recognition(db);own.start();clock[0]=300;
        assertTrue(own.read(view.actorId(),player).orElseThrow().complete());assertFalse(own.read(view.actorId(),player).orElseThrow().known());
        own.onEvent(interaction(250,view.actorId(),CoreEventDetail.InteractionAction.ATTACK));
        assertTrue(own.read(view.actorId(),player).orElseThrow().known());
        final var reloaded=recognition(db);reloaded.start();
        assertTrue(reloaded.read(view.actorId(),player).orElseThrow().known());
        assertFalse(reloaded.read(view.actorId(),UUID.randomUUID()).orElseThrow().complete(),"restart is not proof of subscription coverage before startup");
    }
    @Test void exactCommittedExchangeRecognisesItsTypedPlayerParty(VillagerDatabase db) {
        final var own=recognition(db);own.start();clock[0]=300;
        final var id=new ExchangeRequestId(UUID.randomUUID());
        trades.put(id,new CompletedTradeRecord(id,new ExchangeParty(ExchangePartyKind.PLAYER,player.toString()),
            new ExchangeParty(ExchangePartyKind.ACTOR,view.actorId().value().toString()),List.of(),List.of(),0,1,Instant.ofEpochMilli(250)));
        own.onEvent(new CoreEvent(2,CoreEventKind.EXCHANGE,Optional.of(view.actorId()),Optional.of(id.value().toString()),"exchange_completed",1,
            Instant.ofEpochMilli(250),Optional.of(new CoreEventDetail.RequestEnded(CoreEventDetail.RequestFamily.EXCHANGE,true,Optional.empty())),UUID.randomUUID()));
        assertTrue(own.read(view.actorId(),player).orElseThrow().known());
    }
    @Test void replacementAndLateOldBodyContactNeverBecomeNewIncarnationRecognition(VillagerDatabase db) {
        final var own=recognition(db);own.start();clock[0]=300;own.onEvent(interaction(250,view.actorId(),CoreEventDetail.InteractionAction.USE));
        current=new VillagerResident(current.owner(),UUID.randomUUID(),"New",current.scheduleKind(),400);
        clock[0]=500;own.onEvent(interaction(250,view.actorId(),CoreEventDetail.InteractionAction.USE));
        final var fact=own.read(view.actorId(),player).orElseThrow();assertFalse(fact.known());assertFalse(fact.complete());
    }
    @Test void failedContactWriteOrUnresolvedIncarnationMakesAbsenceUnknown(VillagerDatabase db) throws Exception {
        final var own=recognition(db);own.start();clock[0]=300;
        db.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_contact BEFORE INSERT ON resident_player_contacts BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        own.onEvent(interaction(250,view.actorId(),CoreEventDetail.InteractionAction.USE));
        assertFalse(own.read(view.actorId(),player).orElseThrow().complete());
        final var fresh=recognition(db);clock[0]=100;fresh.start();clock[0]=300;
        fresh.onEvent(interaction(250,ActorId.random(),CoreEventDetail.InteractionAction.USE));
        assertFalse(fresh.read(view.actorId(),player).orElseThrow().complete());
    }
    @Test void firstGreetingUsesPriorKnowledgeThenTheSameUnnamedPlayerIsRecognised(VillagerDatabase db) {
        final var own=recognition(db);own.start();clock[0]=300;
        final var greetings=new VillagerPlayerGreetings(view.actorId()::equals,100,actor->.5,actor->0);
        greetings.recognition(own::read);
        greetings.relations(identity->VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of())));
        final var captured=new VillagerResidentView(current,view.snapshot(),view.world(),view.position(),view.phase(),view.onDuty(),view.villageKey(),view.villageCenter());
        final var holds=new VillagerEngagementRegistry();
        final var first=interaction(250,view.actorId(),CoreEventDetail.InteractionAction.USE);
        greetings.onEvent(first);own.onEvent(first);
        assertEquals(0,greetings.tick(1,VillagerResidentViews.capture(1,captured),holds,Set.of()));
        final var next=interaction(300,view.actorId(),CoreEventDetail.InteractionAction.USE);
        greetings.onEvent(next);own.onEvent(next);
        assertEquals(1,greetings.tick(2,VillagerResidentViews.capture(2,captured),holds,Set.of()));
        assertEquals(102,holds.activeFor(view.actorId()).orElseThrow().expiresTick());
    }
    @Test void aCoverageGapAfterCaptureInvalidatesThePendingAbsenceDecision(VillagerDatabase db) {
        final var own=recognition(db);own.start();clock[0]=300;
        final var greetings=new VillagerPlayerGreetings(view.actorId()::equals,100,actor->.5,actor->0);
        greetings.recognition(own::read);greetings.relations(identity->VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of())));
        greetings.onEvent(interaction(250,view.actorId(),CoreEventDetail.InteractionAction.USE));
        own.onEvent(interaction(250,ActorId.random(),CoreEventDetail.InteractionAction.USE));
        final var captured=new VillagerResidentView(current,view.snapshot(),view.world(),view.position(),view.phase(),view.onDuty(),view.villageKey(),view.villageCenter());
        final var holds=new VillagerEngagementRegistry();
        assertEquals(1,greetings.tick(1,VillagerResidentViews.capture(1,captured),holds,Set.of()));
        assertEquals(101,holds.activeFor(view.actorId()).orElseThrow().expiresTick());
    }
}
