package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerReplacementCoordinator}: death debt from Core's lifecycle events,
 * dead-actor removal, a trading village retaining its fisherman at dawn, a second death that night named as
 * waiting on the village's spent admission, recovery of an older promised
 * miner, a dead civilian replaced by a guard while the
 * village is short of guards, resolution of residents the directory has not indexed, a resident
 * whose body Core lost put back as itself, no replacement for a bed buried under the surface,
 * whose debt and roster row go instead, a living guest kept through a buried or player-claimed synthetic slot,
 * and a bed whose chunk is not loaded given its replacement at dawn through
 * a scoped Core lease even when the village has no surviving resident. A complete current observation is required.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerReplacementCoordinatorTest {
    @Test
    void recordsDeathRemovesTheDeadActorAndReplacesTheResidentAtTheNightsDawn(
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, 64, 0, Material.RED_BED);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "fisherman", "female"
        );
        final VillagerResident resident = new VillagerResident(
            owner, UUID.randomUUID(), "Opal", VillagerScheduleKind.EARLY_RISER, 0L
        );
        final UUID entityId = UUID.randomUUID();
        final ActorSnapshot alive = VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, true, entityId
        );
        core.actors.register(alive);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(resident);
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 6, 64, 0, "guard", "male"), UUID.randomUUID(), "Rhys",
            VillagerScheduleKind.NIGHT_GUARD, 0L
        ));
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "guard", "female"), UUID.randomUUID(), "Mara",
            VillagerScheduleKind.DAY_GUARD, 0L
        ));
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 10, 64, 0, "guard", "male"), UUID.randomUUID(), "Tobin",
            VillagerScheduleKind.NIGHT_GUARD, 0L
        ));
        final VillagerResidentDirectory directory_ = new VillagerResidentDirectory();
        directory_.refresh(List.of(new VillagerResidentDirectory.LiveResident(resident, alive)));
        final long[] clock = {10_000L};
        final List<String> observed = new ArrayList<>();
        final VillagerResidentObserver observer = new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident recorded) {
                observed.add("recorded:" + recorded.identityName());
            }

            @Override
            public void residentDied(final VillagerResident deceased, final String cause) {
                observed.add("died:" + deceased.identityName() + ":" + cause);
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
                observed.add("replaced:" + previous.identityName() + ">" + replacement.identityName());
            }

            @Override
            public void residentRemoved(final VillagerResident removed) {
                observed.add("removed:" + removed.identityName());
            }
        };
        roster.attach(observer);
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            roster,
            directory_,
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> id.equals(world.worldId()) ? world.world() : null,
            () -> clock[0],
            observer,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of()
        );

        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.ACTOR_LIFECYCLE), coordinator::onLifecycleEvent);
        core.events.publish(CoreEventKind.ACTOR_LIFECYCLE, owner.actorId(), entityId.toString(), "actor_unbound");
        assertEquals(0, coordinator.pendingCount());
        core.events.publish(CoreEventKind.ACTOR_LIFECYCLE, owner.actorId(), entityId.toString(), "actor_died_mob_attack");
        assertEquals(1, coordinator.pendingCount());
        final VillagerReplacementDebt queuedDebt = coordinator.pendingDebts().getFirst();
        assertEquals(owner, queuedDebt.owner(), "the village keeps its fishing trade when it can trade for stone");
        assertEquals(VillagerScheduleKind.EARLY_RISER, queuedDebt.scheduleKind());
        assertEquals(queuedDebt, new VillagerReplacementDebtStore(database).load().get(owner.bedSlotKey()));
        assertTrue(coordinator.recordDeath(ActorId.random(), "lava").isEmpty());
        assertEquals("replacement_already_pending", coordinator.recordDeath(owner.actorId(), "lava").orElseThrow().code());
        assertEquals(List.of("died:Opal:mob_attack"), observed);
        assertEquals(List.of(owner.actorId()), core.actors.removed, "the dead actor goes at death, not when its replacement comes");

        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, false, entityId
        ));
        world.time(23_600L);
        assertEquals("idle", coordinator.tick().code());

        clock[0] += VillagerReplacementCoordinator.DEATH_COOLDOWN_MILLIS;
        coordinator.holdWhileAlarmed(village -> true);
        assertEquals("idle", coordinator.tick().code(), "no replacement while the village is alarmed");
        assertTrue(coordinator.lastAdmissionRefusal(owner.bedSlotKey()).orElseThrow()
            .startsWith("replacement_village_alarmed:"));
        coordinator.holdWhileAlarmed(village -> false);
        coordinator.holdUnsafePlaces((worldId, x, y, z) -> true);
        assertEquals("idle", coordinator.tick().code());
        assertTrue(coordinator.lastAdmissionRefusal(owner.bedSlotKey()).orElseThrow()
            .startsWith("replacement_unsafe_place:"));
        coordinator.holdUnsafePlaces((worldId, x, y, z) -> false);
        final var bed = ai.epic.villagers.core.VillagerWorldPositions.blockCenter(world.world(), 4, 64, 0);
        core.perception.hostiles = List.of(new ai.epic.core.api.perception.HostileSighting(
            UUID.randomUUID(), "minecraft:zombie", bed));
        core.perception.hostileAreaComplete = false;
        world.time(10_000L);
        assertEquals("idle", coordinator.tick().code());
        assertTrue(core.perception.hostileCenters.isEmpty(), "no bedside scan before the village's dawn");
        world.time(23_600L);
        assertEquals("idle", coordinator.tick().code(), "one known hostile at the actual bed holds this debt even on a partial read");
        assertEquals(List.of(VillagerBedsideThreats.readCenter(bed)), core.perception.hostileCenters);
        assertFalse(coordinator.pendingDebts().getFirst().provisioningStarted());
        assertTrue(core.mannequins.requests.isEmpty());
        // A creeper sealed in a cave 12 blocks under the bed, as at Stonefield on 2026-11-28, holds nothing.
        core.perception.hostiles = List.of(new ai.epic.core.api.perception.HostileSighting(UUID.randomUUID(), "minecraft:creeper",
            ai.epic.villagers.core.VillagerWorldPositions.blockCenter(world.world(), 5, 52, 1), false));
        core.perception.hostileAreaComplete = true;
        final VillagerReplacementSummary submitted = coordinator.tick();

        assertEquals("replacement_provision_pending", submitted.code(), "a sealed cave mob does not hold the bed");
        assertEquals(List.of(owner.actorId(), owner.actorId()), core.actors.removed, "and one Core holds again goes then too");
        assertEquals(1, core.mannequins.requests.size());
        final ActorSpawnRequestId requestId = core.mannequins.requests.keySet().iterator().next();
        assertEquals(owner.ownerKey(), core.mannequins.requests.get(requestId).ownerKey());
        assertTrue(coordinator.pendingDebts().getFirst().provisioningStarted());

        core.mannequins.complete(requestId);
        final VillagerReplacementSummary ready = coordinator.tick();

        assertEquals("replacement_ready", ready.code());
        assertEquals(0, coordinator.pendingCount());
        final VillagerResident replacement = roster.byOwner(owner).orElseThrow();
        assertEquals(queuedDebt.replacementName(), replacement.identityName());
        assertTrue(!"Opal".equals(replacement.identityName()));
        assertEquals(VillagerScheduleKind.EARLY_RISER, replacement.scheduleKind());
        assertEquals(
            List.of("died:Opal:mob_attack", "replaced:Opal>" + replacement.identityName()), observed
        );

        // A second death in the same village that night waits for the next dawn and says so (live 2026-11-28 on the test server:
        // Frederick's status named no reason while Stonefield's admissions went to other beds).
        world.set(6, 64, 0, Material.RED_BED);
        final VillageBedOwnerKey rhys = new VillageBedOwnerKey(world.worldId(), 6, 64, 0, "guard", "male");
        core.actors.register(VillagerCoreApiFixture.snapshot(rhys.actorId(), rhys.ownerKey(), null, true, UUID.randomUUID()));
        // A creeper's blast is typed player_explosion; the line names the creeper (Core API 3.51; live 2026-12-01 on the test server).
        final List<String> logged = new java.util.ArrayList<>();
        final java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { logged.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("test").addHandler(capture);
        try {
            assertEquals("replacement_queued", coordinator.recordDeath(rhys.actorId(), "player_explosion",
                java.util.Optional.of("minecraft:creeper")).orElseThrow().code());
        } finally {
            Logger.getLogger("test").removeHandler(capture);
        }
        assertTrue(logged.stream().anyMatch(line -> line.contains("(died: player_explosion by minecraft:creeper)")), logged.toString());
        clock[0] += VillagerReplacementCoordinator.DEATH_COOLDOWN_MILLIS;
        assertEquals("idle", coordinator.tick().code(), "the village's one replacement this night is spent");
        assertTrue(coordinator.lastAdmissionRefusal(rhys.bedSlotKey()).orElseThrow()
            .startsWith("replacement_night_admission_spent:"), coordinator.lastAdmissionRefusal(rhys.bedSlotKey()).toString());
        assertTrue(core.mannequins.requests.size() == 1, "no second body is asked of Core");
    }

    @Test
    void anAlreadyRecordedMinerKeepsTheOriginalRoleIdentityAndShiftAtDawn(final VillagerDatabase database) throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        core.perception.hostiles = List.of();
        world.set(4, 64, 0, Material.RED_BED);
        world.time(23_600L);
        final var former = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "fisherman", "male");
        final var promised = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "miner", "male");
        final var original = new VillagerReplacementDebt(UUID.randomUUID(), promised, VillagerScheduleKind.DAY_GUARD,
            "Alan", "Lee", 1L, 2L, false, former);
        final var store = new VillagerReplacementDebtStore(database);
        store.save(List.of(original));
        final var roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(former, UUID.randomUUID(), "Alan", VillagerScheduleKind.EARLY_RISER, 0L));
        final var coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(), store,
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 10L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, store.load());
        assertEquals(original, coordinator.pendingDebts().getFirst());
        assertEquals("replacement_provision_pending", coordinator.tick().code());
        final var request = core.mannequins.requests.keySet().iterator().next();
        assertEquals(promised.ownerKey(), core.mannequins.requests.get(request).ownerKey());
        core.mannequins.complete(request);
        assertEquals("replacement_ready", coordinator.tick().code());
        final var successor = roster.byOwner(promised).orElseThrow();
        assertEquals(original.replacementId(), successor.identityId());
        assertEquals(original.scheduleKind(), successor.scheduleKind());
    }

    @Test
    void aReplacementWhoseHouseIsOpenArrivesInAClosedShelterAndKeepsItsBed(final VillagerDatabase database) throws Exception {
        // "Hold until closed": "It arrives as a bedless guest in a closed house ... and takes its own bed once
        // the house is repaired". Live on the test server twenty replacements were brought to one open house and each was killed there.
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        core.perception.hostiles = List.of();
        world.set(4, 64, 0, Material.RED_BED);
        world.time(23_600L);
        final var bed = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "miner", "male");
        final var debt = new VillagerReplacementDebt(UUID.randomUUID(), bed, VillagerScheduleKind.DAY_GUARD, "Alan", "Lee", 1L, 2L,
            false, bed);
        final var store = new VillagerReplacementDebtStore(database);
        store.save(List.of(debt));
        final var coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, VillagerResidentRoster.load(database), new VillagerResidentDirectory(), store,
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 10L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, store.load());
        coordinator.openHouse((village, owner) -> owner.equals(bed));
        coordinator.tick();
        assertTrue(core.mannequins.requests.isEmpty(), "with no closed building to take it in, it waits");
        assertTrue(coordinator.lastAdmissionRefusal(bed.bedSlotKey()).toString().contains("replacement_house_open"));

        final var shelter = new ai.epic.core.api.WorldPosition(world.worldId(), "minecraft:overworld", 20.5D, 64.0D, 3.5D, 0.0F, 0.0F);
        coordinator.shelter(village -> java.util.Optional.of(shelter));
        assertEquals("replacement_provision_pending", coordinator.tick().code());
        final var request = core.mannequins.requests.values().iterator().next();
        assertEquals(bed.ownerKey(), request.ownerKey(), "it keeps its own bed");
        assertEquals(shelter, request.anchoredSpawn(), "it arrives in the shelter, not the open house");
    }

    @Test
    void replacesADeadCivilianWithAGuardWhileTheVillageIsShortOfGuards(
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, 64, 0, Material.RED_BED);
        world.time(23_600L);
        final VillageBedOwnerKey farmer = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female");
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(farmer, UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 0L));
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 6, 64, 0, "guard", "male"), UUID.randomUUID(), "Rhys",
            VillagerScheduleKind.NIGHT_GUARD, 0L
        ));
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "baker", "male"), UUID.randomUUID(), "Dale",
            VillagerScheduleKind.STANDARD, 0L
        ));
        roster.put(new VillagerResident(
            new VillageBedOwnerKey(world.worldId(), 10, 64, 0, "weaver", "female"), UUID.randomUUID(), "Elsa",
            VillagerScheduleKind.STANDARD, 0L
        ));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            farmer.actorId(), farmer.ownerKey(), null, false, UUID.randomUUID()
        ));
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            roster,
            new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> world.world(),
            () -> 1L,
            VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of()
        );

        assertEquals("replacement_queued", coordinator.recordDeath(farmer.actorId(), "mob_attack").orElseThrow().code());
        final VillagerReplacementDebt debt = coordinator.pendingDebts().getFirst();
        assertEquals("guard", debt.owner().professionId());
        assertEquals(VillagerScheduleKind.DAY_GUARD, debt.scheduleKind());
        assertEquals(farmer, debt.deceasedOwner());
        assertTrue(coordinator.replacing(debt.owner()));
        assertFalse(coordinator.replacing(farmer));
        assertEquals(debt, new VillagerReplacementDebtStore(database).load().get(debt.bedSlotKey()));

        assertEquals("replacement_provision_pending", coordinator.forceOne().code());
        assertEquals(List.of(farmer.actorId()), core.actors.removed);
        final ActorSpawnRequestId requestId = core.mannequins.requests.keySet().iterator().next();
        assertEquals(debt.owner().ownerKey(), core.mannequins.requests.get(requestId).ownerKey());
        core.mannequins.complete(requestId);
        assertEquals("replacement_ready", coordinator.forceOne().code());
        assertEquals("guard", roster.byBedSlot(farmer.bedSlotKey()).orElseThrow().owner().professionId());
        assertFalse(coordinator.replacing(debt.owner()));
    }

    @Test
    void removesADeadResidentsActorAtDeathAndAtItsFirstBodyMissingReport(final VillagerDatabase database) throws Exception {
        // Minds, as director, 2026-11-14: Victoria of 775 drowned on 2026-11-13; her actor stayed and was reported
        // body-missing at every start, while her replacement waited.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey other = new VillageBedOwnerKey(world.worldId(), 12, 64, 0, "farmer", "female");
        world.set(12, 64, 0, Material.RED_BED);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(other, UUID.randomUUID(), "Victoria", VillagerScheduleKind.EARLY_RISER, 7L));
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 1L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, Map.of()
        );
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.ACTOR_LIFECYCLE), coordinator::onLifecycleEvent);
        core.actors.register(VillagerCoreApiFixture.snapshot(other.actorId(), other.ownerKey(), null, false, UUID.randomUUID()));
        assertEquals("replacement_queued", coordinator.recordDeath(other.actorId(), "drown").orElseThrow().code());
        assertEquals(List.of(other.actorId()), core.actors.removed, "removed at death");
        // As an older build left it: the dead actor still registered.
        core.actors.register(VillagerCoreApiFixture.snapshot(other.actorId(), other.ownerKey(), null, false, UUID.randomUUID()));
        core.events.publish(CoreEventKind.ACTOR_LIFECYCLE, other.actorId(), "minecraft:overworld,784.3,62.4,1106.7", "actor_body_missing");
        assertEquals(List.of(other.actorId(), other.actorId()), core.actors.removed, "and at its first body-missing report");
        assertEquals(1, coordinator.pendingCount());
        assertTrue(!coordinator.pendingDebts().getFirst().restore(), "a new character, not Victoria put back");
    }

    @Test
    void putsBackAResidentWhoseBodyIsMissingAsItselfAtTheNextDawn(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.perception.hostiles = List.of();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, 64, 0, Material.RED_BED);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female");
        final VillagerResident farmer = new VillagerResident(owner, UUID.randomUUID(), "Opal", VillagerScheduleKind.EARLY_RISER, 7L);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(farmer);
        core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()));
        final List<String> observed = new ArrayList<>();
        final VillagerResidentObserver observer = new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident recorded) {
                observed.add("recorded:" + recorded.identityName());
            }

            @Override
            public void residentDied(final VillagerResident deceased, final String cause) {
                observed.add("died:" + deceased.identityName());
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
                observed.add("replaced:" + previous.identityName() + ">" + replacement.identityName());
            }

            @Override
            public void residentRemoved(final VillagerResident removed) {
                observed.add("removed:" + removed.identityName());
            }
        };
        roster.attach(observer);
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 1L, observer,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, Map.of()
        );

        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.ACTOR_LIFECYCLE), coordinator::onLifecycleEvent);
        // A travelling trader on the road has no body by design: it is not put back.
        coordinator.sparingBodiless(owner.actorId()::equals);
        core.events.publish(CoreEventKind.ACTOR_LIFECYCLE, owner.actorId(), "minecraft:overworld,774.677,78.000,1166.583",
            "actor_body_missing");
        assertTrue(coordinator.pendingDebts().isEmpty());
        coordinator.sparingBodiless(actorId -> false);
        core.events.publish(CoreEventKind.ACTOR_LIFECYCLE, owner.actorId(), "minecraft:overworld,774.677,78.000,1166.583",
            "actor_body_missing");
        final VillagerReplacementDebt debt = coordinator.pendingDebts().getFirst();
        assertTrue(debt.restore());
        assertEquals(farmer.identityId(), debt.replacementId());
        assertEquals(owner, debt.owner());
        assertEquals("replacement_already_pending", coordinator.recordDeath(owner.actorId(), "starve").orElseThrow().code());

        world.time(12_000L);
        assertEquals("idle", coordinator.tick().code(), "a body is put back at dawn, as a replacement is");
        world.time(23_600L);
        assertEquals("replacement_provision_pending", coordinator.tick().code());
        assertEquals(List.of(owner.actorId()), core.actors.removed);
        final ActorSpawnRequestId requestId = core.mannequins.requests.keySet().iterator().next();
        assertEquals(owner.ownerKey(), core.mannequins.requests.get(requestId).ownerKey());
        core.mannequins.complete(requestId);
        assertEquals("replacement_ready", coordinator.tick().code());

        assertEquals(0, coordinator.pendingCount());
        assertEquals(farmer, roster.byOwner(owner).orElseThrow(), "the same character, row and all");
        assertTrue(observed.isEmpty(), "no death, replacement or new resident is reported: " + observed);
    }

    @Test
    void clearsADebtWhoseActorIsAlreadyLiveAgain(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, 64, 0, Material.RED_BED);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "farmer", "female"
        );
        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, true, UUID.randomUUID()
        ));
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), owner, VillagerScheduleKind.STANDARD, "Opal", "Pearl",
            0L, 0L, false
        );
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            VillagerResidentRoster.load(database),
            new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> world.world(),
            () -> 1L,
            VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of(debt.bedSlotKey(), debt)
        );

        final VillagerReplacementSummary summary = coordinator.tick();

        assertEquals("replacement_already_restored", summary.code());
        assertEquals(0, coordinator.pendingCount());
        assertTrue(core.mannequins.submissions.isEmpty());
    }

    @Test
    void aBuriedBedGetsNoReplacementAndLosesItsResident(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, -20, 0, Material.RED_BED);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, -20, 0, "miner", "female"
        );
        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()
        ));
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 0L));
        final List<String> removed = new ArrayList<>();
        roster.attach(new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident recorded) {
            }

            @Override
            public void residentDied(final VillagerResident deceased, final String cause) {
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
            }

            @Override
            public void residentRemoved(final VillagerResident resident) {
                removed.add(resident.identityName());
            }
        });
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), owner, VillagerScheduleKind.STANDARD, "Irene", "Pearl", 0L, 0L, false
        );
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            roster,
            new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> world.world(),
            () -> 1L,
            VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of(debt.bedSlotKey(), debt)
        );

        assertEquals("replacement_bed_retired", coordinator.tick().code());
        assertEquals(List.of(owner.actorId()), core.actors.removed);
        assertEquals(0, coordinator.pendingCount());
        assertTrue(roster.byOwner(owner).isEmpty());
        assertEquals(List.of("Irene"), removed);
        assertTrue(core.mannequins.submissions.isEmpty());
    }

    @Test
    void aDeadGuestsPlaceIsRetiredAndNobodyIsMadeForIt(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(4, 64, 0, Material.RED_BED); // even a bed standing there changes nothing: the place is a guest's
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "miner", "female");
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 0L));
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), owner, VillagerScheduleKind.STANDARD, "Irene", "Pearl", 0L, 0L, false
        );
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(), new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 1L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, Map.of(debt.bedSlotKey(), debt)
        );
        coordinator.guestSlots(slot -> slot.equals(owner.bedSlotKey()));

        assertEquals("replacement_bed_retired", coordinator.tick().code());
        assertEquals(0, coordinator.pendingCount());
        assertTrue(roster.byOwner(owner).isEmpty());
        assertTrue(core.mannequins.submissions.isEmpty(), "no new character is made for a guest's place");
    }

    @Test
    void aGuestWhoseActorCoreLostIsPutBackAtItsPlaceAsItself(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey place = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "miner", "female");
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident guest = new VillagerResident(place, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 0L);
        roster.put(guest);
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(), new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 1L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, Map.of()
        );
        coordinator.guestSlots(slot -> slot.equals(place.bedSlotKey()));

        assertTrue(coordinator.putBack(guest, "the road").orElseThrow().accepted());
        assertTrue(coordinator.putBack(guest, "the road").isEmpty(), "once");
        core.perception.hostiles = List.of();
        world.time(23_600L); // dawn, when a body is put back, as a replacement is
        assertEquals("replacement_provision_pending", coordinator.tick().code());
        assertEquals(1, coordinator.pendingCount(), "a put-back at a guest's place is not retired, though no bed stands there");
        assertTrue(roster.byOwner(place).isPresent());
        assertEquals(place.ownerKey(), core.mannequins.requests.values().iterator().next().ownerKey(), "the same owner key is ensured again");
    }

    @Test
    void aLivingGuestReturnsAtTheCheckedSurfaceAboveItsBuriedSlot(final VillagerDatabase database) throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 33, 0, "miner", "female");
        final var guest = new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.EARLY_RISER, 7L);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(guest);
        final var coordinator = debts(database, world, core, roster, List.of());
        coordinator.guestSlots(owner.bedSlotKey()::equals);
        coordinator.putBack(guest, "the road");
        world.time(23_600L);
        world.unloadedChunks.add("0,0");
        coordinator.tickAtRest();
        assertEquals(1, core.survey.retains.size());
        assertTrue(core.mannequins.requests.isEmpty());

        world.unloadedChunks.clear();
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(true);
        world.set(4, 64, 0, Material.WATER);
        coordinator.tickAtRest();
        assertEquals(guest, VillagerResidentRoster.load(database).byOwner(owner).orElseThrow());
        assertEquals(guest.identityId(), new VillagerReplacementDebtStore(database).load().get(owner.bedSlotKey()).replacementId());
        assertTrue(core.mannequins.requests.isEmpty(), "wet ground holds the living guest");

        world.set(4, 64, 0, Material.STONE);
        coordinator.holdUnsafePlaces((worldId, x, y, z) -> y == 65);
        coordinator.tickAtRest();
        assertTrue(core.perception.hostileCenters.isEmpty(), "remembered danger holds the physical surface");
        coordinator.holdUnsafePlaces((worldId, x, y, z) -> false);
        final var surface = ai.epic.villagers.core.VillagerWorldPositions.blockCenter(world.world(), 4, 65, 0);
        core.perception.hostiles = List.of(new ai.epic.core.api.perception.HostileSighting(UUID.randomUUID(), "minecraft:zombie", surface));
        coordinator.tickAtRest();
        assertEquals(List.of(VillagerBedsideThreats.readCenter(surface)), core.perception.hostileCenters);
        assertTrue(core.mannequins.requests.isEmpty(), "hostility is checked at the surface");

        core.perception.hostiles = List.of();
        coordinator.tickAtRest();
        final var request = core.mannequins.submissions.getFirst();
        assertEquals(surface, request.anchoredSpawn());
        assertEquals(ai.epic.core.api.mannequin.MannequinSpawnPlacement.EXACT_STANCE, request.spawnPlacement());
        assertEquals(owner.ownerKey(), request.ownerKey());
        core.mannequins.complete(core.mannequins.requests.keySet().iterator().next());
        coordinator.tickAtRest();
        assertEquals(List.of(guest), VillagerResidentRoster.load(database).all());
        assertTrue(new VillagerReplacementDebtStore(database).load().isEmpty());
        assertEquals(1, core.mannequins.submissions.size());
    }

    @Test
    void aClaimedGuestPlaceKeepsTheOriginalCharacterAndDebt(final VillagerDatabase database) throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 33, 0, "miner", "female");
        final var guest = new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 7L);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(guest);
        final var points = new ArrayList<org.bukkit.Location>();
        final long[] clock = {1L};
        final var coordinator = debts(database, world, core, roster, List.of(), new VillagerPlayerBedClaims(() -> points, () -> clock[0]));
        coordinator.guestSlots(owner.bedSlotKey()::equals);
        coordinator.putBack(guest, "the road");
        world.time(23_600L);
        world.unloadedChunks.add("0,0");
        coordinator.tickAtRest();
        assertEquals(1, core.survey.retains.size());

        world.unloadedChunks.clear();
        world.set(4, 64, 0, Material.STONE);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(true);
        core.perception.hostiles = List.of();
        points.add(world.location(4.5D, 65D, 0.5D)); // acquired after the cached pre-lease read
        coordinator.tickAtRest();
        assertTrue(core.mannequins.requests.isEmpty());
        assertTrue(coordinator.pendingDebts().getFirst().restore());
        assertEquals(guest, VillagerResidentRoster.load(database).byOwner(owner).orElseThrow());
        assertFalse(new VillagerReplacementDebtStore(database).load().get(owner.bedSlotKey()).provisioningStarted());

        points.set(0, world.location(4.5D, 33D, 0.5D));
        clock[0] += VillagerPlayerBedClaims.REFRESH_MILLIS;
        coordinator.tickAtRest();
        assertTrue(core.mannequins.requests.isEmpty(), "the original slot's player claim still holds the surface return");
        points.clear();
        clock[0] += VillagerPlayerBedClaims.REFRESH_MILLIS;
        coordinator.tickAtRest();
        assertEquals(1, core.mannequins.submissions.size(), "a refused site leaves its dawn open");
        assertEquals(owner.ownerKey(), core.mannequins.submissions.getFirst().ownerKey());
    }

    @Test
    void aGuestsRecordedDeathSupersedesItsPendingPutBack(final VillagerDatabase database) throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "miner", "female");
        final var guest = new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 7L);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(guest);
        final var coordinator = debts(database, world, core, roster, List.of());
        coordinator.guestSlots(owner.bedSlotKey()::equals);
        coordinator.putBack(guest, "the road");
        world.time(23_600L);
        core.perception.hostiles = List.of();
        coordinator.tickAtRest();
        final var request = core.mannequins.requests.keySet().iterator().next();
        // A body that returned independently died while the missing-body ensure was queued.
        core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()));
        assertEquals("replacement_queued", coordinator.recordDeath(owner.actorId(), "drown").orElseThrow().code());
        assertFalse(new VillagerReplacementDebtStore(database).load().get(owner.bedSlotKey()).restore());
        assertEquals(List.of(request), core.mannequins.cancelled);
        assertTrue(coordinator.putBack(guest, "the road").isEmpty());
        assertEquals("replacement_bed_retired", coordinator.forceOne().code());
        assertTrue(VillagerResidentRoster.load(database).byOwner(owner).isEmpty());
        assertEquals(1, core.mannequins.submissions.size(), "neither a new character nor another put-back was submitted");
    }

    @Test
    void aBedWithNoRoomOverItIsRetiredAndStillJoinsItsVillage(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        // villagers-review, 2026-11-15: a buried bed retired in the middle of a village must not split it.
        world.set(4, 64, 0, Material.RED_BED);
        world.set(4, 65, 0, Material.DIRT);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "miner", "female"
        );
        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()
        ));
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Irene", VillagerScheduleKind.STANDARD, 0L));
        final List<String> removed = new ArrayList<>();
        roster.attach(new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident recorded) {
            }

            @Override
            public void residentDied(final VillagerResident deceased, final String cause) {
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
            }

            @Override
            public void residentRemoved(final VillagerResident resident) {
                removed.add(resident.identityName());
            }
        });
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), owner, VillagerScheduleKind.STANDARD, "Irene", "Pearl", 0L, 0L, false
        );
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            roster,
            new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> world.world(),
            () -> 1L,
            VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of(debt.bedSlotKey(), debt)
        );
        final List<VillageBedOwnerKey> standing = new ArrayList<>();
        coordinator.stillStanding(standing::add);

        assertEquals("replacement_bed_retired", coordinator.tick().code());
        assertEquals(List.of(owner.actorId()), core.actors.removed);
        assertEquals(0, coordinator.pendingCount());
        assertTrue(roster.byOwner(owner).isEmpty());
        assertEquals(List.of("Irene"), removed);
        assertTrue(core.mannequins.submissions.isEmpty());
        assertEquals(List.of(owner), standing, "the bed still stands and still joins its village's beds");
    }

    @Test
    void resolvesADeathTheDirectoryHasNotIndexedThroughTheRegisteredOwnerKey(
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "farmer", "female"
        );
        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()
        ));
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 0L));
        final VillagerReplacementCoordinator coordinator = new VillagerReplacementCoordinator(
            Logger.getLogger("test"),
            core.actors,
            roster,
            new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(),
            id -> world.world(),
            () -> 1L,
            VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L),
            core.survey,
            core.perception,
            Map.of()
        );

        assertEquals("replacement_queued", coordinator.recordDeath(owner.actorId(), "lava").orElseThrow().code());
        assertEquals("Opal", coordinator.pendingDebts().getFirst().deceasedName());
    }

    @Test
    void replacesTheLastResidentAtAnUnattendedBedOnlyAfterCompleteCurrentSafety(final VillagerDatabase database)
        throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female");
        final var debt = owed(owner, "Estelle", "Pearl");
        final var roster = VillagerResidentRoster.load(database);
        roster.put(new VillagerResident(owner, UUID.randomUUID(), "Estelle", VillagerScheduleKind.STANDARD, 0L));
        final var coordinator = debts(database, world, core, roster, List.of(debt));
        world.unloadedChunks.add("0,0");
        world.time(12_000L);
        coordinator.tickAtRest();
        assertTrue(core.survey.retains.isEmpty());
        world.time(23_600L);
        coordinator.tickAtRest();
        assertEquals(1, core.survey.retains.size());
        final var lease = core.survey.retains.getFirst();
        assertEquals(VillagerOwnership.PLUGIN_KEY, lease.owner());
        assertEquals(16, lease.radius());
        assertEquals(ai.epic.villagers.core.VillagerWorldPositions.blockCenter(world.world(), 4, 64, 0), lease.center());
        assertTrue(core.mannequins.requests.isEmpty());

        world.unloadedChunks.clear();
        world.set(4, 64, 0, Material.RED_BED);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(true);
        core.perception.hostiles = List.of();
        core.perception.hostileAreaComplete = false;
        coordinator.tickAtRest();
        assertEquals(List.of(lease, lease), core.survey.retains);
        assertTrue(core.mannequins.requests.isEmpty(), "empty partial observation cannot authorize birth");
        core.perception.hostileAreaComplete = true;
        core.perception.hostiles = List.of(new ai.epic.core.api.perception.HostileSighting(
            UUID.randomUUID(), "minecraft:zombie", lease.center()));
        coordinator.tickAtRest();
        assertEquals(List.of(lease), core.survey.releases);
        assertTrue(core.mannequins.requests.isEmpty());
        assertFalse(coordinator.pendingDebts().getFirst().provisioningStarted(), "no admission spent");
        world.unloadedChunks.add("0,0");
        coordinator.tickAtRest();
        final var secondLease = core.survey.retains.getLast();
        assertFalse(lease.id().equals(secondLease.id()));
        world.unloadedChunks.clear();
        core.perception.hostiles = List.of();
        coordinator.tickAtRest();
        assertEquals(1, core.mannequins.requests.size());
        final ActorSpawnRequestId requestId = core.mannequins.requests.keySet().iterator().next();
        assertEquals(owner.ownerKey(), core.mannequins.requests.get(requestId).ownerKey());
        assertEquals(ai.epic.core.api.actor.ActorChunkResidencyPolicy.CORE_TICKETS,
            core.mannequins.requests.get(requestId).chunkResidencyPolicy());
        assertEquals(List.of(lease), core.survey.releases, "keep the second footprint while Core creates the body");
        core.mannequins.complete(requestId);
        coordinator.tickAtRest();
        assertEquals("Pearl", roster.byOwner(owner).orElseThrow().identityName());
        assertEquals(0, coordinator.pendingCount());
        assertEquals(List.of(lease, secondLease), core.survey.releases);
    }

    @Test
    void unavailableAreaDoesNotStarveAnotherBedAndParkAndStopReleaseExactHandles(final VillagerDatabase database)
        throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var first = owed(new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female"), "A", "C");
        final var second = owed(new VillageBedOwnerKey(world.worldId(), 7, 64, 0, "guard", "male"), "B", "D");
        final var coordinator = debts(database, world, core, VillagerResidentRoster.load(database), List.of(first, second));
        world.unloadedChunks.add("0,0");
        world.time(23_500L);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.UNAVAILABLE, "existing_area_absent", "no saved terrain");
        coordinator.tickAtRest();
        assertEquals(1, core.survey.retains.size(), "one new attempt in a pass");
        assertEquals(core.survey.retains, core.survey.releases);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(false);
        coordinator.tickAtRest();
        assertEquals(2, core.survey.retains.size());
        assertEquals(7.5D, core.survey.retains.getLast().center().x());
        coordinator.suspend();
        assertEquals(core.survey.retains, core.survey.releases);
        coordinator.tickAtRest();
        coordinator.stop();
        assertEquals(core.survey.retains, core.survey.releases);
        assertEquals(2, coordinator.pendingCount());
        assertTrue(core.mannequins.requests.isEmpty());
    }

    @Test
    void aBedRemovedWhileItsAreaWarmsCannotProduceAResident(final VillagerDatabase database) throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var debt = owed(new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female"), "E", "F");
        final var coordinator = debts(database, world, core, VillagerResidentRoster.load(database), List.of(debt));
        world.unloadedChunks.add("0,0");
        world.time(23_600L);
        coordinator.tickAtRest();
        world.unloadedChunks.clear();
        world.set(4, 64, 0, Material.OAK_PLANKS);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(true);
        coordinator.tickAtRest();
        assertEquals(List.of(core.survey.retains.getFirst()), core.survey.releases);
        assertEquals(1, coordinator.pendingCount());
        assertTrue(core.mannequins.requests.isEmpty());
    }

    @Test
    void newPlayerClaimDuringWarmupProtectsTheBedEvenIfTheOldClaimReadIsCached(final VillagerDatabase database)
        throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female");
        final var debt = owed(owner, "E", "F");
        final List<org.bukkit.Location> claims = new ArrayList<>();
        final var coordinator = debts(database, world, core, VillagerResidentRoster.load(database), List.of(debt),
            new VillagerPlayerBedClaims(() -> claims, () -> 1L));
        world.unloadedChunks.add("0,0");
        world.time(23_600L);
        coordinator.tickAtRest();
        assertEquals(1, core.survey.retains.size());
        claims.add(new org.bukkit.Location(world.world(), 4.5D, 64D, 0.5D));
        world.unloadedChunks.clear();
        world.set(4, 64, 0, Material.RED_BED);
        core.survey.area = ignored -> ai.epic.core.api.ApiResult.success(true);
        core.perception.hostiles = List.of();
        coordinator.tickAtRest();
        assertEquals(0, coordinator.pendingCount(), "a claimed bed is retired");
        assertTrue(core.mannequins.requests.isEmpty());
        assertEquals(List.of(core.survey.retains.getFirst()), core.survey.releases);
    }

    @Test
    void anOngoingRaidStillProtectsADepopulatedHomeBetweenWavesAtDawn(final VillagerDatabase database)
        throws Exception {
        final var world = new VillagerWorldFixture();
        final var core = new VillagerCoreApiFixture();
        final var owner = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, "farmer", "female");
        final var coordinator = debts(database, world, core, VillagerResidentRoster.load(database),
            List.of(owed(owner, "E", "F")));
        final List<org.bukkit.Location> ongoing = new ArrayList<>();
        final var watch = new ai.epic.villagers.runtime.VillagerRaidWatch(ignored -> List.copyOf(ongoing), Logger.getLogger("test"));
        coordinator.holdDuringRaid((key, current, homes) -> watch.atReplacement(current, homes));
        world.set(4, 64, 0, Material.RED_BED);
        world.time(23_600L);
        core.perception.hostiles = List.of();
        ongoing.add(world.location(22, 64, 0));
        coordinator.tickAtRest();
        assertTrue(core.mannequins.requests.isEmpty(), "an ongoing village raid holds even with no hostile at the bed");
        assertFalse(coordinator.pendingDebts().getFirst().provisioningStarted());
        ongoing.clear();
        ongoing.add(world.location(500, 64, 500));
        coordinator.tickAtRest();
        assertEquals(1, core.mannequins.requests.size(), "a different village's raid does not spend this bed's dawn");
    }

    private static VillagerReplacementDebt owed(final VillageBedOwnerKey owner, final String old, final String next) {
        return new VillagerReplacementDebt(UUID.randomUUID(), owner, VillagerScheduleKind.STANDARD, old, next, 0L, 0L, false);
    }

    private static VillagerReplacementCoordinator debts(final VillagerDatabase database, final VillagerWorldFixture world,
        final VillagerCoreApiFixture core, final VillagerResidentRoster roster, final List<VillagerReplacementDebt> debts) {
        return debts(database, world, core, roster, debts, new VillagerPlayerBedClaims(List::of, () -> 1L));
    }

    private static VillagerReplacementCoordinator debts(final VillagerDatabase database, final VillagerWorldFixture world,
        final VillagerCoreApiFixture core, final VillagerResidentRoster roster, final List<VillagerReplacementDebt> debts,
        final VillagerPlayerBedClaims claims) {
        return new VillagerReplacementCoordinator(Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> world.world(), () -> 1L, VillagerResidentObserver.NONE,
            claims, core.survey, core.perception, debts.stream().collect(
                java.util.stream.Collectors.toMap(VillagerReplacementDebt::bedSlotKey, java.util.function.Function.identity())));
    }
}
