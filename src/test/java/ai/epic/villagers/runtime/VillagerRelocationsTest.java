package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemCosmetics;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerForgetOutcome;
import ai.epic.villagers.population.VillagerParkedInventories;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentProvisioner;
import ai.epic.villagers.population.VillagerSkinCatalog;
import ai.epic.villagers.population.VillagerResidentObserver;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link VillagerRelocations}: a forgotten village's resident becomes a guest of the nearest other village as the
 * same character in the same Core actor with nobody removed, is held and walked there on a simulated road that is asked
 * again only after a rest when it fails, arrives and is freed, keeps its journey across a reload, and is not sent, which
 * the forecast says with its reason, before the villages are read, when there is no other village, when it is a trader on a
 * trip or when Core has no actor for it, nor when Core refuses the rekey; a park, a refused road, a
 * shut-in body and a restart in the middle of the road each keep the journey; a traveller that left the roster ends it. Parking a simulated traveller restores its reported road position and capsule inventory.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerRelocationsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final Set<ActorId> onTrips = new HashSet<>();
    private final Set<String> forgottenSlots = new HashSet<>();
    private final List<String> removed = new ArrayList<>();
    private VillagerResidentRoster roster;

    private VillagerRelocations relocations(final VillagerDatabase database) throws Exception {
        if (this.roster == null) {
            this.roster = VillagerResidentRoster.load(database);
            this.roster.attach(new VillagerResidentObserver() {
                @Override public void residentRecorded(final VillagerResident recorded) { }
                @Override public void residentDied(final VillagerResident deceased, final String cause) { }
                @Override public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) { }
                @Override public void residentRemoved(final VillagerResident resident) { VillagerRelocationsTest.this.removed.add(resident.identityName()); }
            });
        }
        final VillagerRelocations relocations = new VillagerRelocations(database, this.core.actors, this.core.navigation, this.engagements,
            this.roster, () -> this.onTrips, (village, worldId, capture) -> Optional.of(VillagerCoreApiFixture.position(700.5D, 64.0D, 0.5D)),
            Logger.getLogger("test"));
        relocations.forgotten(owner -> this.forgottenSlots.contains(owner.bedSlotKey()));
        return relocations;
    }

    private VillagerResident resident(final int bedX, final String name) throws Exception {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, "farmer", "female");
        this.core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, true, UUID.randomUUID()));
        final VillagerResident resident = new VillagerResident(owner, UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L);
        this.roster.put(resident);
        return resident;
    }

    private VillagerResidentView view(final VillagerResident resident, final double x, final String village, final double middleX) {
        return new VillagerResidentView(resident,
            VillagerCoreApiFixture.snapshot(resident.actorId(), resident.owner().ownerKey(), VillagerCoreApiFixture.position(x, 64.0D, 0.5D), true, UUID.randomUUID()),
            this.world.world(), this.world.location(x, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, village, this.world.location(middleX, 64.0D, 0.0D));
    }

    @Test
    void aForgottenVillagesResidentBecomesANearbyVillagesGuestAndIsWalkedThere(final VillagerDatabase database) throws Exception {
        final VillagerRelocations relocations = this.relocations(database);
        final VillagerResident ada = this.resident(0, "Ada");
        final VillagerResident host = this.resident(700, "Hal");
        final VillagerResident far = this.resident(3000, "Far");
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(ada, 0.5D, "village-a", 0.0D), this.view(host, 700.5D, "village-b", 700.0D),
            this.view(far, 3000.5D, "village-c", 3000.0D)));
        this.forgottenSlots.add(ada.bedSlotKey());
        assertEquals(VillagerForgetOutcome.Fate.goes(ada, "village-b"), relocations.fate(ada, "village-a"), "the nearest village that is not forgotten");

        assertTrue(relocations.depart(ada, "village-a"));

        final VillagerResident guest = this.roster.all().stream().filter(resident -> resident.identityId().equals(ada.identityId())).findFirst().orElseThrow();
        assertTrue(this.roster.byOwner(ada.owner()).isEmpty(), "nobody stays on the roster under the forgotten bed");
        assertEquals(ada.actorId(), guest.actorId(), "the same Core actor");
        assertEquals("Ada", guest.identityName());
        assertEquals(701, guest.owner().bedX(), "a place at the new village's middle that no resident has");
        assertTrue(relocations.guestSlot(guest.bedSlotKey()));
        assertEquals(List.of(guest.owner().ownerKey()), this.core.actors.rekeys);
        assertTrue(this.removed.isEmpty(), "a traveller is not removed");
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds());

        relocations.tick(100L, VillagerResidentViews.capture(100L, this.view(guest, 0.5D, "village-b", 700.0D), this.view(host, 700.5D, "village-b", 700.0D)));
        assertEquals(VillagerRelocations.REASON, this.engagements.activeFor(ada.actorId()).orElseThrow().reasonCode());
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(NavigationMode.SIMULATED_TRANSIT, this.core.navigation.submissions.getFirst().mode());
        assertEquals(ada.actorId(), this.core.navigation.submissions.getFirst().actorId());
        final var road = this.core.navigation.requests.keySet().iterator().next();

        relocations.tick(120L, VillagerResidentViews.capture(120L, this.view(guest, 20.5D, "village-b", 700.0D)));
        assertEquals(1, this.core.navigation.submissions.size(), "a road under way is not asked twice");

        // A reload keeps the journey and the guest slot.
        final VillagerRelocations reloaded = this.relocations(database);
        assertEquals(Set.of(ada.actorId()), reloaded.activeActorIds());
        assertTrue(reloaded.guestSlot(guest.bedSlotKey()));

        this.core.navigation.fail(road);
        reloaded.tick(140L, VillagerResidentViews.capture(140L, this.view(guest, 20.5D, "village-b", 700.0D)));
        assertEquals(2, this.core.navigation.submissions.size(), "a road that failed is asked again from where it stands");
        this.core.navigation.fail(lastRoad());
        reloaded.tick(160L, VillagerResidentViews.capture(160L, this.view(guest, 20.5D, "village-b", 700.0D)));
        assertEquals(2, this.core.navigation.submissions.size(), "but not again at once");
        assertTrue(this.engagements.activeFor(ada.actorId()).isEmpty(),
            "between tries it is not held, so an escape from leaves or a pit can reach it");
        reloaded.tick(160L + VillagerRelocations.RETRY_TICKS, VillagerResidentViews.capture(2000L, this.view(guest, 20.5D, "village-b", 700.0D)));
        assertEquals(3, this.core.navigation.submissions.size());

        reloaded.tick(5000L, VillagerResidentViews.capture(5000L, this.view(guest, 690.5D, "village-b", 700.0D)));
        assertTrue(reloaded.activeActorIds().isEmpty(), "arrived");
        assertTrue(this.engagements.activeFor(ada.actorId()).isEmpty(), "and free to live in its new village");
        assertTrue(reloaded.guestSlot(guest.bedSlotKey()), "still a guest until it has a bed");
        reloaded.left(guest.bedSlotKey());
        assertFalse(this.relocations(database).guestSlot(guest.bedSlotKey()));
        assertTrue(this.removed.isEmpty());
    }

    private ai.epic.core.api.navigation.NavigationRequestId lastRoad() {
        ai.epic.core.api.navigation.NavigationRequestId last = null;
        for (var id : this.core.navigation.requests.keySet()) {
            last = id;
        }
        return last;
    }

    @Test
    void nobodyIsSentWithoutAnotherVillageOnATradersTripOrWhenCoreRefuses(final VillagerDatabase database) throws Exception {
        final VillagerRelocations relocations = this.relocations(database);
        final VillagerResident ada = this.resident(0, "Ada");
        final VillagerResident bea = this.resident(4, "Bea");
        assertEquals("the villages have not been read yet since the server started", relocations.fate(ada, "village-a").reason());
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(ada, 0.5D, "village-a", 2.0D), this.view(bea, 4.5D, "village-a", 2.0D)));
        this.forgottenSlots.add(ada.bedSlotKey());
        this.forgottenSlots.add(bea.bedSlotKey());
        final String nowhere = "no other village of that world has a resident with a living body now";
        assertEquals(VillagerForgetOutcome.Fate.removed(ada, nowhere), relocations.fate(ada, "village-a"), "its own forgotten village is no destination");
        final VillagerResident bodiless = this.resident(8, "Cy");
        assertEquals(nowhere, relocations.fate(bodiless, "village-a").reason(), "nor for a resident the capture holds no body of");
        assertFalse(relocations.depart(ada, "village-a"));

        final VillagerResident host = this.resident(700, "Hal");
        relocations.tick(2L, VillagerResidentViews.capture(2L, this.view(ada, 0.5D, "village-a", 2.0D), this.view(host, 700.5D, "village-b", 700.0D)));
        this.onTrips.add(ada.actorId());
        assertEquals("away on a trader's trip", relocations.fate(ada, "village-a").reason());
        assertFalse(relocations.depart(ada, "village-a"), "a trader on a trip is not sent");
        this.onTrips.clear();
        assertEquals(Optional.of("village-b"), relocations.fate(bodiless, "village-a").goesTo(), "an actor whose body is not loaded can be sent");
        this.core.actors.remove(VillagerOwnership.PLUGIN_KEY, bodiless.actorId());
        assertEquals("EpicAI-Core has no actor for it: parked, or its body is lost", relocations.fate(bodiless, "village-a").reason());
        assertFalse(relocations.depart(bodiless, "village-a"), "what cannot be sent is never said to go");
        this.core.actors.rekeyFails = true;
        assertFalse(relocations.depart(ada, "village-a"));
        assertTrue(this.roster.byOwner(ada.owner()).isPresent(), "refused by Core, it stays where the sweep will find it");
        assertFalse(relocations.guestSlot(ada.owner().worldUuid() + ":700:64:0"));
        assertTrue(relocations.activeActorIds().isEmpty());
        assertTrue(this.relocations(database).activeActorIds().isEmpty(), "and no journey was left behind");
    }

    @Test
    void aParkARefusedOrShutInRoadAndARestartMidRoadEachKeepTheJourney(final VillagerDatabase database) throws Exception {
        VillagerRelocations relocations = this.relocations(database);
        final VillagerResident ada = this.resident(0, "Ada");
        final VillagerResident host = this.resident(700, "Hal");
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(ada, 0.5D, "village-a", 0.0D), this.view(host, 700.5D, "village-b", 700.0D)));
        this.forgottenSlots.add(ada.bedSlotKey());
        assertTrue(relocations.depart(ada, "village-a"));
        final VillagerResident guest = this.roster.all().stream().filter(resident -> resident.identityId().equals(ada.identityId())).findFirst().orElseThrow();

        // Parked, or its chunk unloaded: no body is in the capture. The journey waits and nothing is asked of Core.
        relocations.tick(100L, VillagerResidentViews.capture(100L, this.view(host, 700.5D, "village-b", 700.0D)));
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds());
        assertTrue(this.core.navigation.submissions.isEmpty());

        // Core has no actor for it at all, as after an unpark that could not set it down: after a while it is handed
        // on to be put back at its place in the new village, once.
        final List<String> lost = new ArrayList<>();
        relocations.onLost(resident -> lost.add(resident.identityName()));
        this.core.actors.remove(VillagerOwnership.PLUGIN_KEY, ada.actorId());
        relocations.tick(110L, VillagerResidentViews.capture(110L, this.view(host, 700.5D, "village-b", 700.0D)));
        assertTrue(lost.isEmpty(), "not at once");
        relocations.tick(110L + VillagerRelocations.LOST_TICKS, VillagerResidentViews.capture(900L, this.view(host, 700.5D, "village-b", 700.0D)));
        relocations.tick(120L + VillagerRelocations.LOST_TICKS, VillagerResidentViews.capture(910L, this.view(host, 700.5D, "village-b", 700.0D)));
        assertEquals(List.of("Ada"), lost);
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds(), "its journey is kept until it stands in its new village");
        this.core.actors.register(VillagerCoreApiFixture.snapshot(ada.actorId(), guest.owner().ownerKey(), null, true, UUID.randomUUID()));

        // Back with a body, but another request still drives it: Core refuses the road, and it is asked again later.
        final var other = this.core.navigation.submit(new ai.epic.core.api.navigation.NavigationRequest(VillagerOwnership.PLUGIN_KEY, ada.actorId(),
            VillagerCoreApiFixture.position(3.5D, 64.0D, 0.5D), ai.epic.core.api.navigation.NavigationPriority.ROUTINE,
            NavigationMode.SIMULATED_TRANSIT, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, VillagerTraderRoad.ARRIVAL,
            ai.epic.core.api.navigation.GroundGait.WALK)).value().orElseThrow();
        relocations.tick(200L, VillagerResidentViews.capture(200L, this.view(guest, 0.5D, "village-b", 700.0D)));
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds(), "a refused road ends no journey");
        assertTrue(relocations.lines().getFirst().endsWith("road=not asked"));
        this.core.navigation.fail(other);
        relocations.tick(200L + VillagerRelocations.RETRY_TICKS, VillagerResidentViews.capture(1400L, this.view(guest, 0.5D, "village-b", 700.0D)));
        assertFalse(relocations.lines().getFirst().endsWith("road=not asked"), "asked again once the rest is over");
        final int asked = this.core.navigation.submissions.size();

        // A restart in the middle of the road: the stored journey and its request are taken up, not asked twice.
        relocations = this.relocations(database);
        relocations.tick(1500L, VillagerResidentViews.capture(1500L, this.view(guest, 300.5D, "village-b", 700.0D)));
        assertEquals(asked, this.core.navigation.submissions.size());
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds());

        // Shut in: the road fails where it stands. The journey is kept and the road asked again after the rest, never at once.
        this.core.navigation.fail(lastRoad());
        relocations.tick(1520L, VillagerResidentViews.capture(1520L, this.view(guest, 300.5D, "village-b", 700.0D)));
        relocations.tick(1540L, VillagerResidentViews.capture(1540L, this.view(guest, 300.5D, "village-b", 700.0D)));
        assertEquals(asked + 1, this.core.navigation.submissions.size());
        assertEquals(Set.of(ada.actorId()), relocations.activeActorIds());
        assertTrue(this.roster.byOwner(ada.owner()).isEmpty(), "and at no point is it back under the forgotten bed");
        assertTrue(this.removed.isEmpty());
    }

    @Test
    void parkingRestoresTheTravellerFromItsOwnRoadAndCapsule(@TempDir final Path directory, final VillagerDatabase database) throws Exception {
        final VillagerRelocations relocations = this.relocations(database);
        final VillagerResident ada = this.resident(0, "Ada");
        final VillagerResident host = this.resident(700, "Hal");
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(ada, 0.5D, "village-a", 0.0D), this.view(host, 700.5D, "village-b", 700.0D)));
        this.forgottenSlots.add(ada.bedSlotKey());
        assertTrue(relocations.depart(ada, "village-a"));
        final VillagerResident guest = this.roster.all().stream().filter(r -> r.identityId().equals(ada.identityId())).findFirst().orElseThrow();
        relocations.tick(2L, VillagerResidentViews.capture(2L, this.view(guest, 0.5D, "village-b", 700.0D)));
        final var road = lastRoad();
        final var position = VillagerCoreApiFixture.position(317.5D, 72.0D, -2.5D);
        this.core.navigation.positions.put(road, position);
        this.core.navigation.states.put(road, NavigationState.SIMULATING);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(guest.actorId(), guest.owner().ownerKey(),
            VillagerCoreApiFixture.position(10.5D, 70.0D, 1.5D), false, UUID.randomUUID(), ActorLifecycleState.SIMULATED, ActorChunkResidencyPolicy.CORE_TICKETS));
        final var reload = this.relocations(database);
        assertTrue(reload.onTheRoadAt(guest.identityId(), host.actorId()).isEmpty());
        assertTrue(reload.onTheRoadAt(host.identityId(), guest.actorId()).isEmpty());

        final var helmet = new ItemStackSnapshot(new ItemKey("minecraft:leather_helmet"), 1, 1, OptionalInt.of(5), OptionalInt.of(55),
            false, Map.of(), true, Optional.empty(), Optional.of("Ada"), Map.of(),
            new ItemCosmetics(Optional.of("<gold>Ada</gold>"), Optional.of(false), OptionalInt.of(0x121212),
                Optional.of(new ItemCosmetics.Trim("minecraft:iron", "minecraft:coast"))));
        this.core.inventory.unreadable.add(guest.actorId());
        this.core.inventory.stored.put(guest.actorId(), new InventorySnapshot(guest.actorId(), List.of(),
            Map.of(EquipmentSlot.HEAD, helmet), Map.of(helmet.key(), 1), true, 42L, Instant.EPOCH));
        final var luck = new ai.epic.core.api.state.StatusEffectSnapshot("minecraft:luck", 1, java.time.Duration.ofSeconds(60), true, true);
        this.core.state.storedVitals.put(guest.actorId(), new ai.epic.core.api.state.ActorVitalsSnapshot(guest.actorId(), true,
            12, 20, 1, 6, 1.5f, 0.25f, 18, 90, List.of(luck)));
        final VillagerResidentParking parking = parking(directory);
        parking.bodilessPlaces(reload::onTheRoadAt);
        parking.bodilessInventories(actor -> { throw new AssertionError("Core has the capsule inventory"); });
        assertTrue(this.core.inventory.snapshot(guest.actorId()).value().isEmpty());
        assertEquals(2, parking.park(List::of).removed());

        final VillagerResidentParking restarted = parking(directory);
        assertTrue(restarted.unpark());
        restarted.tick();
        final var request = this.core.mannequins.submissions.stream().filter(submitted -> submitted.ownerKey().equals(guest.owner().ownerKey())).findFirst().orElseThrow();
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(12, 1, 6, 1.5f, 0.25f, 18, 90,
            List.of(new ai.epic.core.api.mannequin.MannequinEffect("minecraft:luck", 1, 1200, true))), request.bodyState().orElseThrow());
        assertEquals(position, request.anchoredSpawn());
        assertEquals(ai.epic.core.api.mannequin.MannequinSpawnPlacement.EXACT_STANCE, request.spawnPlacement());
        List.copyOf(this.core.mannequins.requests.keySet()).forEach(this.core.mannequins::complete);
        restarted.tick();
        final var returned = this.core.mannequins.loadouts.get(guest.owner().ownerKey());
        assertEquals(Map.of(EquipmentSlot.HEAD, helmet), returned.equipment());
        assertTrue(returned.minimumInventory().isEmpty(), "the equipped helmet is not restored again as storage");
        assertTrue(VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME)).identities().isEmpty());
        this.core.navigation.fail(road);
        assertTrue(reload.onTheRoadAt(guest.identityId(), guest.actorId()).isEmpty(), "a terminal road cannot locate the new actor");
    }

    @Test
    void unreadableUnboundTravellerKeepsItsActorAndJourney(@TempDir final Path directory, final VillagerDatabase database) throws Exception {
        final var relocations = this.relocations(database);
        final var traveller = this.resident(0, "Ada");
        final var neighbour = this.resident(700, "Hal");
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(traveller, 0.5D, "village-a", 0.0D),
            this.view(neighbour, 700.5D, "village-b", 700.0D)));
        this.forgottenSlots.add(traveller.bedSlotKey());
        assertTrue(relocations.depart(traveller, "village-a"));
        final var guest = this.roster.all().stream().filter(r -> r.identityId().equals(traveller.identityId())).findFirst().orElseThrow();
        this.core.actors.register(VillagerCoreApiFixture.snapshot(guest.actorId(), guest.owner().ownerKey(),
            VillagerCoreApiFixture.position(317.5D, 72.0D, -2.5D), false, UUID.randomUUID()));
        this.core.inventory.unreadable.add(guest.actorId());
        final var reload = this.relocations(database);
        final var parking = parking(directory);
        parking.relocating(reload::relocating);
        parking.bodilessPlaces(reload::onTheRoadAt);
        final var refusal = assertThrows(java.io.IOException.class, () -> parking.park(List::of));
        assertTrue(refusal.getMessage().contains("Ada"));
        assertTrue(parking.active());
        assertTrue(this.core.actors.byOwnerKey(guest.owner().ownerKey()).succeeded());
        assertTrue(reload.relocating(guest.identityId()));
        assertTrue(this.core.mannequins.submissions.isEmpty());
    }

    private VillagerResidentParking parking(final Path directory) throws Exception {
        return VillagerResidentParking.load(directory.resolve(VillagerResidentParking.FILE_NAME), this.core.actors, this.core.mannequins,
            this.core.inventory, this.core.state, this.roster, new VillagerResidentProvisioner(this.core.mannequins, this.core.actors,
                new VillagerResidentPresentation(VillagerSkinCatalog.empty())), worldId -> this.world.world(), Logger.getLogger("test"));
    }

    @Test
    void aTravellerThatLeftTheRosterEndsItsJourney(final VillagerDatabase database) throws Exception {
        final VillagerRelocations relocations = this.relocations(database);
        final VillagerResident ada = this.resident(0, "Ada");
        final VillagerResident host = this.resident(700, "Hal");
        relocations.tick(1L, VillagerResidentViews.capture(1L, this.view(ada, 0.5D, "village-a", 0.0D), this.view(host, 700.5D, "village-b", 700.0D)));
        this.forgottenSlots.add(ada.bedSlotKey());
        assertTrue(relocations.depart(ada, "village-a"));
        final VillagerResident guest = this.roster.all().stream().filter(resident -> resident.identityId().equals(ada.identityId())).findFirst().orElseThrow();
        this.roster.remove(guest.bedSlotKey());
        relocations.tick(50L, VillagerResidentViews.capture(50L, this.view(host, 700.5D, "village-b", 700.0D)));
        assertTrue(relocations.lines().isEmpty());
        assertTrue(this.relocations(database).lines().isEmpty());
        assertEquals(VillagerOwnership.PLUGIN_KEY.value().isEmpty(), false);
    }
}
