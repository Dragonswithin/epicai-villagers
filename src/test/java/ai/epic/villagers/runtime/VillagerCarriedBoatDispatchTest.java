package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.navigation.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.population.*;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerCarriedBoatDispatchTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView view=VillagerResidentViews.view(world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Instant[] now={Instant.ofEpochSecond(1000)};
    final boolean[] materials={true};
    final Set<UUID> live=new HashSet<>();
    final VillagerBoatTravel boats=new VillagerBoatTravel(core.navigation,actor->ApiResult.success(view.snapshot()),actor->Optional.of(view.resident()),key->false,()->now[0],v->materials[0]);
    VillagerCarriedBoatTasks tasks;
    VillagerCarriedBoatDispatch dispatch;
    final VillagerRequestId owner=VillagerRequestId.random();
    final NavigationRequest route=VillagerNavigationRequests.visit(view.actorId(),world.location(35,64,20),NavigationPriority.INTERACTIVE);
    void setup(VillagerDatabase db){tasks=new VillagerCarriedBoatTasks(db);dispatch=new VillagerCarriedBoatDispatch(tasks,boats,core.navigation,()->now[0],live::contains);live.add(owner.value());boats.tick(VillagerResidentViews.capture(1,view),false);}
    ApiResult<NavigationRequestId> submit(){return dispatch.submit(owner,view,route,200);}
    long carriedGrants(){return core.navigation.vehicleGrantCalls.stream().filter(call->call.grant().carried().isPresent()).count();}
    UUID body(){return VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow();}

    @Test void fullOriginalIntentCommitsBeforeAnyMaterialPermissionOrNavigation(VillagerDatabase db)throws Exception {
        setup(db);
        core.navigation.beforeNavigationSubmit=request->{
            var persisted=new VillagerCarriedBoatTasks(db).get(owner.value()).orElseThrow();
            assertEquals(request,persisted.request());assertEquals(view.resident().identityId(),persisted.identity());assertEquals(body(),persisted.body());
            assertEquals(world.worldId(),persisted.world());assertEquals(now[0].plusSeconds(10),persisted.permission().expiresAt());
            assertEquals(VillagerCarriedBoatTasks.State.PREPARED,persisted.state());
        };
        var root=submit().value().orElseThrow();assertEquals(1,carriedGrants());assertTrue(core.navigation.requests.get(root).submissionKey().isPresent());
        var persisted=new VillagerCarriedBoatTasks(db).get(owner.value()).orElseThrow();assertEquals(Optional.of(root),persisted.root());
        assertEquals(VillagerCarriedBoatTasks.State.SUBMITTED,persisted.state());
        int calls=core.navigation.submissions.size();assertEquals(root,submit().value().orElseThrow());assertEquals(calls,core.navigation.submissions.size());
    }

    @Test void failedFullIntentWriteCannotGrantOrSubmit(VillagerDatabase db)throws Exception {
        setup(db);db.write(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER no_intent BEFORE INSERT ON carried_boat_tasks BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        assertEquals("carried_intent_write_unavailable",submit().code());assertEquals(0,carriedGrants());assertTrue(core.navigation.submissions.isEmpty());
    }

    @Test void aForeignTargetWorldCannotBeSavedAsTheCurrentBodyWorld(VillagerDatabase db)throws Exception {
        setup(db);var foreign=new WorldPosition(UUID.randomUUID(),"minecraft:the_nether",30,64,20,0,0);
        assertEquals("carried_body_world_unavailable",dispatch.submit(owner,view,route.withTarget(foreign),200).code());
        assertTrue(tasks.all().isEmpty());assertEquals(0,carriedGrants());assertTrue(core.navigation.submissions.isEmpty());
    }

    @Test void conflictingPersistedActorMetadataFailsClosedOnReload(VillagerDatabase db)throws Exception {
        setup(db);submit();
        db.write(c->{try(var s=c.prepareStatement("UPDATE carried_boat_tasks SET actor_id=?")){s.setString(1,UUID.randomUUID().toString());s.executeUpdate();}});
        var reloaded=new VillagerCarriedBoatTasks(db);assertFalse(reloaded.readable());assertTrue(reloaded.all().isEmpty());
        assertTrue(reloaded.blocked(view.resident().identityId(),UUID.randomUUID()));
    }

    @Test void unreadableIntentStorageAllowsOnlyUnkeyedUnrelatedWalking(VillagerDatabase db)throws Exception {
        setup(db);db.write(c->{try(var s=c.createStatement()){s.execute("DROP TABLE carried_boat_tasks");}});
        tasks=new VillagerCarriedBoatTasks(db);assertFalse(tasks.readable());dispatch=new VillagerCarriedBoatDispatch(tasks,boats,core.navigation,()->now[0],live::contains);
        var result=submit();assertTrue(result.value().isPresent());assertTrue(core.navigation.submissions.getLast().submissionKey().isEmpty());assertEquals(0,carriedGrants());
    }

    @Test void lostReplyAndRestartNeverReissueOrSelectAReplacementKey(VillagerDatabase db)throws Exception {
        setup(db);core.navigation.loseNavigationSubmitReply=true;
        assertEquals("carried_navigation_reply_unknown",submit().code());assertEquals(1,core.navigation.submissions.size());
        var original=core.navigation.submissions.getFirst();assertEquals(VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,tasks.get(owner.value()).orElseThrow().state());
        core.navigation.loseNavigationSubmitReply=false;
        tasks=new VillagerCarriedBoatTasks(db);dispatch=new VillagerCarriedBoatDispatch(tasks,boats,core.navigation,()->now[0],live::contains);
        assertEquals("carried_navigation_recovery_review",submit().code());assertEquals(1,core.navigation.submissions.size());
        assertEquals(original,tasks.get(owner.value()).orElseThrow().request());
        assertEquals(1,carriedGrants());
    }

    @Test void aPersistedPreparedIntentAfterRestartIsNotPermissionForItsFirstCall(VillagerDatabase db)throws Exception {
        setup(db);var prepared=tasks.prepare(owner.value(),view.resident().identityId(),body(),route,now[0].plusSeconds(10)).orElseThrow();
        tasks=new VillagerCarriedBoatTasks(db);dispatch=new VillagerCarriedBoatDispatch(tasks,boats,core.navigation,()->now[0],live::contains);
        assertEquals("carried_navigation_recovery_review",submit().code());assertTrue(core.navigation.submissions.isEmpty());assertEquals(0,carriedGrants());
        assertEquals(prepared.task().request(),tasks.get(owner.value()).orElseThrow().request());
    }

    @Test void failedAcceptedRootWriteCancelsOnlyTheKnownRootAndNeverRetries(VillagerDatabase db)throws Exception {
        setup(db);db.write(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER no_root BEFORE UPDATE ON carried_boat_tasks WHEN NEW.root_id<>'' BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        assertEquals("carried_root_write_unavailable",submit().code());assertEquals(1,core.navigation.requests.size());assertEquals(1,core.navigation.cancelled.size());
        assertEquals(VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,tasks.get(owner.value()).orElseThrow().state());assertTrue(tasks.get(owner.value()).orElseThrow().root().isEmpty());
        assertFalse(submit().succeeded());assertEquals(1,core.navigation.submissions.size());
    }

    @Test void originalPayloadAndExpiryCannotChangeUnderABusyRetry(VillagerDatabase db)throws Exception {
        setup(db);var busy=core.navigation.submit(route).value().orElseThrow();
        assertEquals("actor_navigation_active",submit().code());var original=tasks.get(owner.value()).orElseThrow();
        core.navigation.arrive(busy);boats.tick(VillagerResidentViews.capture(2,view),false);now[0]=now[0].plusSeconds(1);
        var changed=route.withTarget(VillagerCoreApiFixture.position(36,64,20));
        assertEquals("carried_intent_conflict",dispatch.submit(owner,view,changed,999).code());
        assertEquals(original.request(),tasks.get(owner.value()).orElseThrow().request());assertEquals(original.permission(),tasks.get(owner.value()).orElseThrow().permission());
    }

    @Test void observedBusyRetryKeepsOriginalKeyPayloadAndDeadline(VillagerDatabase db)throws Exception {
        setup(db);var busy=core.navigation.submit(route).value().orElseThrow();assertEquals("actor_navigation_active",submit().code());
        var original=tasks.get(owner.value()).orElseThrow();core.navigation.arrive(busy);boats.tick(VillagerResidentViews.capture(2,view),false);
        now[0]=now[0].plusSeconds(1);var accepted=submit();assertTrue(accepted.value().isPresent());
        assertEquals(original.request(),core.navigation.submissions.getLast());assertEquals(original.permission(),tasks.get(owner.value()).orElseThrow().permission());
    }

    @Test void expiryIsNotRenewedOrResetForRetry(VillagerDatabase db)throws Exception {
        setup(db);var busy=core.navigation.submit(route).value().orElseThrow();submit();core.navigation.arrive(busy);boats.tick(VillagerResidentViews.capture(2,view),false);
        now[0]=now[0].plusSeconds(11);int calls=core.navigation.submissions.size();assertEquals("carried_task_expired",submit().code());assertEquals(calls,core.navigation.submissions.size());
    }

    @Test void sameRootKnownTerminalClosesButDoesNotClaimABoatWasReturned(VillagerDatabase db)throws Exception {
        setup(db);var root=submit().value().orElseThrow();core.navigation.arrive(root);dispatch.end(owner);
        assertEquals(VillagerCarriedBoatTasks.State.CLOSED,tasks.get(owner.value()).orElseThrow().state());
        int calls=core.navigation.submissions.size();assertEquals(root,submit().value().orElseThrow());assertEquals(calls,core.navigation.submissions.size());
        assertTrue(core.inventory.counts.isEmpty(),"no return item is minted or inferred");
    }

    @Test void missingRootOrMaterialReviewNeverClosesAnIntent(VillagerDatabase db)throws Exception {
        setup(db);var root=submit().value().orElseThrow();core.navigation.requests.remove(root);dispatch.end(owner);
        assertEquals(VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,tasks.get(owner.value()).orElseThrow().state());
        assertFalse(submit().succeeded());assertEquals(1,core.navigation.submissions.size());
    }

    @Test void exactTerminalRootWithActiveNativeCleanupStillRequiresReview(VillagerDatabase db)throws Exception {
        setup(db);var root=submit().value().orElseThrow();core.navigation.arrive(root);
        core.navigation.vehicleTrips.put(view.actorId(),new VehicleTripSnapshot(view.actorId(),root,body(),UUID.randomUUID(),VehicleTravelKind.BOAT,
            VehicleTripPhase.RECOVERING_BOAT,route.target(),Optional.empty(),Optional.empty(),Optional.empty(),VillagerBoatTravel.BOATS,4));
        dispatch.end(owner);assertEquals(VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,tasks.get(owner.value()).orElseThrow().state());
        core.navigation.vehicleTrips.clear();live.clear();dispatch.recover();assertEquals(VillagerCarriedBoatTasks.State.CLOSED,tasks.get(owner.value()).orElseThrow().state());
    }

    @Test void accountingOrCraftReservationsDisableMaterialPermissionWithoutBlockingOrdinaryWalking(VillagerDatabase db)throws Exception {
        setup(db);materials[0]=false;var root=submit().value().orElseThrow();assertTrue(core.navigation.requests.get(root).submissionKey().isEmpty());
        assertEquals(0,carriedGrants());assertTrue(tasks.all().isEmpty());
    }

    @Test void reviewTaskCannotBlockOrAdoptADifferentCharacter(VillagerDatabase db)throws Exception {
        setup(db);core.navigation.loseNavigationSubmitReply=true;submit();core.navigation.loseNavigationSubmitReply=false;
        assertTrue(tasks.blocked(view.resident().identityId(),UUID.randomUUID()));assertFalse(tasks.blocked(UUID.randomUUID(),UUID.randomUUID()));
    }

    @Test void failedTerminalWriteRetainsMemoryAndDiskThenRetriesWithoutAnotherSubmission(VillagerDatabase db)throws Exception {
        setup(db);var root=submit().value().orElseThrow();core.navigation.arrive(root);
        db.write(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER no_close BEFORE UPDATE ON carried_boat_tasks WHEN NEW.state='CLOSED' BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        dispatch.end(owner);assertEquals(VillagerCarriedBoatTasks.State.SUBMITTED,tasks.get(owner.value()).orElseThrow().state());
        assertEquals(VillagerCarriedBoatTasks.State.SUBMITTED,new VillagerCarriedBoatTasks(db).get(owner.value()).orElseThrow().state());
        db.write(c->{try(var s=c.createStatement()){s.execute("DROP TRIGGER no_close");}});live.clear();dispatch.recover();
        assertEquals(VillagerCarriedBoatTasks.State.CLOSED,tasks.get(owner.value()).orElseThrow().state());assertEquals(1,core.navigation.submissions.size());
    }

    @Test void aTerminalRootReviewFailureCannotBeHiddenByTripAbsence(VillagerDatabase db)throws Exception {
        setup(db);var root=submit().value().orElseThrow();core.navigation.failures.put(root,NavigationFailureReason.REVIEW_REQUIRED);core.navigation.fail(root);
        dispatch.end(owner);assertEquals(VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,tasks.get(owner.value()).orElseThrow().state());
        assertTrue(core.navigation.vehicleTrips.isEmpty());assertEquals(1,core.navigation.submissions.size());
    }

    @Test void actualWorldResetClearsTheIntentsInThatWorld(VillagerDatabase db,@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder)throws Exception {
        setup(db);submit();assertTrue(VillagerWorldReset.run(db,folder,held->Set.of(world.worldId()),java.util.logging.Logger.getLogger("test")).isPresent());
        assertTrue(new VillagerCarriedBoatTasks(db).all().isEmpty());
    }
}
