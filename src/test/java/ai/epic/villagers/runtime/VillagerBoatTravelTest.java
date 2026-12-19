package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.navigation.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.population.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises resident-bound travel grants, trip identity and withdrawal reporting through Core fixtures. */
final class VillagerBoatTravelTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView resident=VillagerResidentViews.view(world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Map<ActorId,VillagerResident> residents=new HashMap<>();
    final Map<ActorId,ActorSnapshot> snapshots=new HashMap<>();
    final Set<String> replacing=new HashSet<>();
    final VillagerBoatTravel travel=new VillagerBoatTravel(core.navigation,
        actor->snapshots.containsKey(actor)?ApiResult.success(snapshots.get(actor)):ApiResult.failure(ApiOutcome.UNAVAILABLE,"snapshot_unavailable","unknown"),
        actor->Optional.ofNullable(residents.get(actor)),replacing::contains,java.time.Instant::now,view->true);
    {residents.put(resident.actorId(),resident.resident());snapshots.put(resident.actorId(),resident.snapshot());}
    VillagerResidentCapture capture(){return VillagerResidentViews.capture(1,resident);}
    void tick(){travel.tick(capture(),false);}
    List<VehicleTravelGrant> grants(){return core.navigation.vehicleGrantCalls.stream().map(FakeNavigation.VehicleGrantCall::grant).toList();}
    UUID body(){return VillagerResidentDirectory.providerEntityId(resident.snapshot()).orElseThrow();}
    VehicleTripSnapshot trip(UUID body,WorldPosition goal,NavigationRequestId root) {
        return new VehicleTripSnapshot(resident.actorId(),root,body,UUID.randomUUID(),VehicleTravelKind.BOAT,VehicleTripPhase.RIDING,goal,
            Optional.empty(),Optional.of(NavigationRequestId.random()),Optional.empty(),VillagerBoatTravel.BOATS,55);
    }
    VehicleTripSnapshot installTrip() {
        var request=VillagerNavigationRequests.visit(resident.actorId(),world.location(30.5,64,30.5),NavigationPriority.ROUTINE);
        var root=core.navigation.submit(request).value().orElseThrow();var value=trip(body(),request.target(),root);
        core.navigation.vehicleTrips.put(resident.actorId(),value);return value;
    }

    @Test void theGrantNamesBoatsAndHorsesButNoDonkeyOrMule() {
        // "Build all three, in order", HORSE in the residents' travel grant second (Core API 3.43).
        assertEquals(java.util.Set.of(VehicleTravelKind.BOAT,VehicleTravelKind.CHEST_BOAT,VehicleTravelKind.HORSE),VillagerBoatTravel.BOATS.kinds());
    }

    @Test void keyedVillageVisitOffersLoadedVehiclesOnly() {
        var loaded=VillagerBoatTravel.loadedOnlyForKeyedGoal(core.navigation,resident.actorId());
        assertTrue(loaded);
        assertEquals(List.of(VillagerBoatTravel.BOATS),grants());
        assertTrue(grants().getFirst().carried().isEmpty());
        assertTrue(core.navigation.submissions.isEmpty(),"the grant itself cannot choose a route or force a mount");
    }

    @Test void grantsOnlyKindsOnceAndNeverSubmitsAGoalOrSuppliesABoat() {
        tick();tick();assertEquals(List.of(VillagerBoatTravel.BOATS),grants());
        assertEquals(VillagerOwnership.PLUGIN_KEY,core.navigation.vehicleGrantCalls.getFirst().owner());
        assertTrue(core.navigation.submissions.isEmpty());assertTrue(core.worldActions.submissions.isEmpty());assertTrue(core.inventory.crafts.isEmpty());
        var sleeping=VillagerResidentViews.withPhase(resident,VillagerDailyPhase.SLEEPING,false);
        travel.tick(VillagerResidentViews.capture(2,sleeping),false);
        assertEquals(1,grants().size(),"permission does not create a second schedule/goal admission policy");
    }

    @Test void restParkStopAndIncompleteEvidenceWithdrawBeforeAnyLaterGrant() {
        tick();travel.tick(capture(),true);assertEquals(List.of(VillagerBoatTravel.BOATS,VehicleTravelGrant.none()),grants());
        tick();travel.tick(VillagerResidentCapture.incomplete(2),false);assertEquals(VehicleTravelGrant.none(),grants().getLast());
        tick();travel.stop();assertEquals(VehicleTravelGrant.none(),grants().getLast());
        int calls=grants().size();travel.stop();assertEquals(calls,grants().size());
    }

    @Test void sameActorNewCharacterRevokesOldPermissionAndCannotReadOldTrip() {
        tick();installTrip();
        residents.put(resident.actorId(),new VillagerResident(resident.resident().owner(),UUID.randomUUID(),"Replacement",VillagerScheduleKind.STANDARD,2));
        tick();assertEquals(VehicleTravelGrant.none(),grants().getLast());
        assertEquals("resident_boat_identity_unconfirmed",travel.trip(resident).code());
    }

    @Test void changedNativeBodyRequiresWithdrawalAndAFreshMatchingCapture() {
        tick();UUID nextBody=UUID.randomUUID();var snapshot=VillagerCoreApiFixture.snapshot(resident.actorId(),resident.resident().owner().ownerKey(),resident.snapshot().position().orElseThrow(),true,nextBody);
        snapshots.put(resident.actorId(),snapshot);tick();assertEquals(VehicleTravelGrant.none(),grants().getLast());
        assertEquals("resident_boat_identity_unconfirmed",travel.trip(resident).code());
        var fresh=new VillagerResidentView(resident.resident(),snapshot,resident.world(),resident.position(),resident.phase(),resident.onDuty(),resident.villageKey(),resident.villageCenter());
        travel.tick(VillagerResidentViews.capture(2,fresh),false);assertEquals(VillagerBoatTravel.BOATS,grants().getLast());
        var old=installTrip();assertEquals("resident_boat_trip_mismatch",travel.trip(fresh).code());
        assertNotEquals(nextBody,old.riderBodyId());
    }

    @Test void lostGrantReplyMustWithdrawBeforeRegranting() {
        core.navigation.throwVehicleGrant.add(resident.actorId());tick();
        core.navigation.throwVehicleGrant.clear();tick();assertEquals(List.of(VillagerBoatTravel.BOATS,VehicleTravelGrant.none()),grants());
        tick();assertEquals(List.of(VillagerBoatTravel.BOATS,VehicleTravelGrant.none(),VillagerBoatTravel.BOATS),grants());
    }

    @Test void failedWithdrawalBlocksAllNewPositivePermissionUntilConfirmed() {
        tick();core.navigation.vehicleGrantAnswers.put(resident.actorId(),ApiResult.failure(ApiOutcome.UNAVAILABLE,"withdraw_unknown","unknown"));
        travel.stop();tick();tick();assertEquals(1,grants().stream().filter(VillagerBoatTravel.BOATS::equals).count());
        assertEquals("resident_boat_identity_unconfirmed",travel.trip(resident).code());
        core.navigation.vehicleGrantAnswers.clear();tick();assertEquals(VehicleTravelGrant.none(),grants().getLast());
        tick();assertEquals(VillagerBoatTravel.BOATS,grants().getLast());
    }

    @Test void refusedWithdrawalReportsOriginalBindingUntilConfirmedNone() {
        tick();
        assertTrue(travel.unconfirmedWithdrawals().isEmpty());
        var actor = resident.actorId();
        var previousBody = body();
        var newBody = UUID.randomUUID();
        var rebound = VillagerCoreApiFixture.snapshot(actor, resident.resident().owner().ownerKey(),
            resident.snapshot().position().orElseThrow(), true, newBody);
        snapshots.put(actor, rebound);
        var current = new VillagerResidentView(resident.resident(), rebound, resident.world(), resident.position(),
            resident.phase(), resident.onDuty(), resident.villageKey(), resident.villageCenter());
        core.navigation.vehicleGrantAnswers.put(actor,
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "withdraw_unknown", "unknown"));
        travel.tick(VillagerResidentViews.capture(2, current), false);
        assertEquals(List.of(VillagerBoatTravel.BOATS, VehicleTravelGrant.none()), grants());
        var warning = travel.unconfirmedWithdrawals().orElseThrow();
        assertTrue(warning.startsWith("Boat permission withdrawal remains unconfirmed for 1 actor(s)"));
        assertTrue(warning.contains("actor=" + actor.value() + " body=" + previousBody
            + " outcome=UNAVAILABLE code=withdraw_unknown"), warning);
        assertFalse(warning.contains(newBody.toString()), warning);

        core.navigation.vehicleGrantAnswers.clear();
        travel.stop();
        assertEquals(VehicleTravelGrant.none(), core.navigation.vehicleGrants.get(actor));
        assertTrue(travel.unconfirmedWithdrawals().isEmpty());
    }

    @Test void thrownWithdrawalDistinguishesMissingTripFromMissingActor() {
        tick();
        var actor = resident.actorId();
        var binding = "actor=" + actor.value() + " body=" + body();
        core.navigation.throwVehicleGrant.add(actor);
        travel.stop();
        assertTrue(travel.unconfirmedWithdrawals().orElseThrow()
            .contains(binding + " exception=java.lang.IllegalStateException"));

        core.navigation.throwVehicleGrant.clear();
        core.navigation.vehicleGrantAnswers.put(actor,
            ApiResult.failure(ApiOutcome.NOT_FOUND, "vehicle_trip_not_active", "trip missing"));
        travel.stop();
        var warning = travel.unconfirmedWithdrawals().orElseThrow();
        assertTrue(warning.contains(binding + " outcome=NOT_FOUND code=vehicle_trip_not_active"), warning);
        assertFalse(warning.contains("exception="), warning);

        core.navigation.vehicleGrantAnswers.put(actor,
            ApiResult.failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor missing"));
        travel.stop();
        assertEquals(List.of(VillagerBoatTravel.BOATS, VehicleTravelGrant.none(), VehicleTravelGrant.none(),
            VehicleTravelGrant.none()), grants());
        assertTrue(travel.unconfirmedWithdrawals().isEmpty());
    }

    @Test void onlyAnOwnerRequiredWithdrawalAndExactMissingActorRetireTheOriginalGrant() {
        var actor = resident.actorId();
        var calls = new ArrayList<ActorId>();
        var answer = new java.util.concurrent.atomic.AtomicReference<>(ApiResult.success(resident.snapshot()));
        var owner = new VillagerBoatTravel(core.navigation, id -> {
            calls.add(id);
            return answer.get();
        }, id -> Optional.ofNullable(residents.get(id)), replacing::contains, java.time.Instant::now, view -> true);
        owner.tick(capture(), false);
        assertEquals(List.of(VillagerBoatTravel.BOATS), grants());
        calls.clear();
        answer.set(ApiResult.failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered"));
        for (var refusal : List.of(
                ApiResult.<VehicleTravelGrant>failure(ApiOutcome.UNAVAILABLE, "vehicle_grant_owner_required", "unknown"),
                ApiResult.<VehicleTravelGrant>failure(ApiOutcome.UNAUTHORIZED, "actor_unauthorized", "unknown"))) {
            core.navigation.vehicleGrantAnswers.put(actor, refusal);
            owner.stop();
            assertTrue(calls.isEmpty());
            assertTrue(owner.unconfirmedWithdrawals().isPresent());
        }
        core.navigation.vehicleGrantAnswers.put(actor,
            ApiResult.failure(ApiOutcome.UNAUTHORIZED, "vehicle_grant_owner_required", "owner required"));
        owner.stop();
        assertEquals(List.of(actor), calls);
        assertTrue(owner.unconfirmedWithdrawals().isEmpty());
        var after = List.copyOf(grants());
        assertEquals(List.of(VillagerBoatTravel.BOATS, VehicleTravelGrant.none(), VehicleTravelGrant.none(), VehicleTravelGrant.none()), after);
        owner.stop();
        assertEquals(after, grants());
    }

    @Test void ownerRefusalKeepsOriginalBindingOnForeignLiveOrUncertainActorLookup() {
        var actor = resident.actorId();
        var lookup = new java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<ApiResult<ActorSnapshot>>>(
            () -> ApiResult.success(resident.snapshot()));
        var owner = new VillagerBoatTravel(core.navigation, id -> { assertEquals(actor,id); return lookup.get().get(); },
            id -> Optional.ofNullable(residents.get(id)), replacing::contains, java.time.Instant::now, view -> true);
        owner.tick(capture(),false);
        core.navigation.vehicleGrantAnswers.put(actor,
            ApiResult.failure(ApiOutcome.UNAUTHORIZED, "vehicle_grant_owner_required", "owner required"));
        var foreign = VillagerCoreApiFixture.snapshot(actor, new OwnerKey("foreign", "owner"),
            resident.snapshot().position().orElseThrow(), true, UUID.randomUUID());
        var replies = List.<java.util.function.Supplier<ApiResult<ActorSnapshot>>>of(
            () -> ApiResult.success(foreign), () -> ApiResult.success(resident.snapshot()),
            () -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "actor_not_found", "unknown"),
            () -> ApiResult.failure(ApiOutcome.NOT_FOUND, "provider_not_found", "unknown"),
            () -> null, () -> { throw new IllegalStateException("unavailable"); });
        for (var reply : replies) {
            lookup.set(reply);
            owner.stop();
            assertTrue(owner.unconfirmedWithdrawals().orElseThrow().contains("actor=" + actor + " body=" + body()
                + " outcome=UNAUTHORIZED code=vehicle_grant_owner_required actor_lookup"));
        }
        assertEquals(1 + replies.size(), grants().size());
        assertEquals(1, grants().stream().filter(VillagerBoatTravel.BOATS::equals).count());
        core.navigation.vehicleGrantAnswers.clear();
        owner.stop();
        assertTrue(owner.unconfirmedWithdrawals().isEmpty());
    }

    @Test void withdrawalWarningBoundsItsSamplesAndReadsWithoutCoreCalls() {
        var reading = new java.util.concurrent.atomic.AtomicBoolean();
        var navigation = (NavigationService) java.lang.reflect.Proxy.newProxyInstance(
            NavigationService.class.getClassLoader(), new Class<?>[]{NavigationService.class},
            (proxy, method, args) -> {
                assertFalse(reading.get(), "warning queried Core navigation: " + method.getName());
                return method.invoke(core.navigation, args);
            });
        var many = new VillagerBoatTravel(navigation, actor -> {
            assertFalse(reading.get(), "warning queried Core for the current actor snapshot");
            return ApiResult.success(snapshots.get(actor));
        }, actor -> Optional.ofNullable(residents.get(actor)), replacing::contains, java.time.Instant::now, view -> true);
        var views = new ArrayList<VillagerResidentView>();
        var expected = new ArrayList<String>();
        for (int bed = 20; bed < 26; bed++) {
            var view = VillagerResidentViews.view(world, bed, "farmer", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false);
            views.add(view);
            residents.put(view.actorId(), view.resident());
            snapshots.put(view.actorId(), view.snapshot());
            expected.add("actor=" + view.actorId().value() + " body="
                + VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow()
                + " outcome=UNAVAILABLE code=withdraw_unknown");
        }
        many.tick(new VillagerResidentCapture(views, true, 1), false);
        assertEquals(Collections.nCopies(6, VillagerBoatTravel.BOATS), grants());
        for (var view : views) {
            core.navigation.vehicleGrantAnswers.put(view.actorId(),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "withdraw_unknown", "unknown"));
        }
        many.stop();
        assertEquals(Collections.nCopies(6, VehicleTravelGrant.none()), grants().subList(6, 12));
        reading.set(true);
        var warning = many.unconfirmedWithdrawals().orElseThrow();
        assertTrue(warning.startsWith("Boat permission withdrawal remains unconfirmed for 6 actor(s)"), warning);
        assertTrue(warning.contains("omitted=2"), warning);
        assertEquals(4, warning.split("actor=", -1).length - 1, warning);
        assertEquals(4L, expected.stream().filter(warning::contains).count(), warning);
        assertEquals(Optional.of(warning), many.unconfirmedWithdrawals());
    }

    @Test void aPreexistingClaimIsWithdrawnNotAdoptedAsNewOwnerWork() {
        installTrip();tick();tick();assertTrue(grants().stream().allMatch(VehicleTravelGrant.none()::equals));
        assertEquals("resident_boat_identity_unconfirmed",travel.trip(resident).code());
        core.navigation.vehicleTrips.clear();tick();assertEquals(VillagerBoatTravel.BOATS,grants().getLast());
    }

    @Test void currentSnapshotLossReplacementPendingOrForeignOwnerNeverAuthorizesBoats() {
        replacing.add(resident.resident().bedSlotKey());tick();assertTrue(grants().isEmpty());replacing.clear();
        snapshots.clear();tick();assertTrue(grants().isEmpty());
        snapshots.put(resident.actorId(),VillagerCoreApiFixture.snapshot(resident.actorId(),new OwnerKey("foreign","owner"),resident.snapshot().position().orElseThrow(),true,body()));
        tick();assertTrue(grants().isEmpty());
        snapshots.put(resident.actorId(),resident.snapshot());tick();snapshots.clear();tick();assertEquals(VehicleTravelGrant.none(),grants().getLast());
    }

    @Test void exactRootBodyWorldAndCharacterJoinPreservesUnknownVehiclePosition() {
        tick();var expected=installTrip();var result=travel.trip(resident).value().orElseThrow();assertEquals(expected,result);assertTrue(result.vehiclePosition().isEmpty());
        int grantCalls=grants().size(),routes=core.navigation.submissions.size();assertEquals(3,travel.report(resident).size());
        assertEquals(grantCalls,grants().size());assertEquals(routes,core.navigation.submissions.size());
        var original=core.navigation.requests.get(expected.requestId());
        core.navigation.requests.put(expected.requestId(),VillagerNavigationRequests.visit(resident.actorId(),world.location(31,64,30),NavigationPriority.ROUTINE));
        assertEquals("resident_boat_root_unconfirmed",travel.trip(resident).code());
        core.navigation.requests.put(expected.requestId(),original);
        core.navigation.vehicleTrips.put(resident.actorId(),trip(UUID.randomUUID(),expected.goal(),expected.requestId()));
        assertEquals("resident_boat_trip_mismatch",travel.trip(resident).code());
    }

    @Test void noCurrentTripNeverMeansTheGoalArrivedOrNativeCleanupFinished() {
        tick();assertEquals(ApiOutcome.NOT_FOUND,travel.trip(resident).outcome());
        assertTrue(travel.report(resident).getLast().contains("no arrival or detachment inferred"));
        core.navigation.vehicleTripAnswers.put(resident.actorId(),ApiResult.failure(ApiOutcome.UNAVAILABLE,"native_review","uncertain"));
        assertEquals(ApiOutcome.UNAVAILABLE,travel.trip(resident).outcome());
        assertTrue(core.navigation.cancelled.isEmpty());
    }
}
