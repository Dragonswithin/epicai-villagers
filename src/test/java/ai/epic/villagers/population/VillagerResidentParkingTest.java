package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerResidentParking}: a park removes every Villagers actor (and no
 * other plugin's), cancels provisions still queued, and keeps sweeping while parked; an unpark
 * ensures the same characters again under their own owner keys and returns to active; the state
 * survives a reload, and a file it cannot trust fails the load. A park keeps what residents carry
 * on disk and the unpark gives each its own back, also after a restart; an inventory whose
 * character left the roster is dropped. A park keeps where each resident stood and its health and
 * hunger, and the unpark makes the body on that spot, or near it where Core finds no stance there,
 * never at its bed, with the health and hunger it was parked with. A simulated actor with missing facts keeps its
 * capsule until parking can complete. Older trader departure readings still restore.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerResidentParkingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void parksEveryResidentAndRestoresTheSameCharacters(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident baker = this.resident(4, "baker", "Ada");
        final VillagerResident guard = this.resident(6, "guard", "Rhys");
        roster.put(baker);
        roster.put(guard);
        this.live(baker);
        this.live(guard);
        final ActorId stranger = ActorId.random();
        this.core.actors.register(VillagerCoreApiFixture.snapshot(
            stranger, new OwnerKey("epicai-loadtest", "row-1"), VillagerCoreApiFixture.position(0, 64, 0), true, UUID.randomUUID()
        ));
        final ActorSpawnRequestId queued = new ActorSpawnRequestId(UUID.randomUUID());
        final List<String> stopped = new ArrayList<>();
        final VillagerResidentParking parking = this.parking(directory, roster);

        final VillagerResidentParking.ParkResult parked = parking.park(() -> {
            stopped.add("behaviors");
            return List.of(queued);
        });

        assertEquals(new VillagerResidentParking.ParkResult(2, 0, true), parked);
        assertEquals(List.of("behaviors"), stopped);
        assertEquals(List.of(queued), this.core.mannequins.cancelled);
        assertEquals(VillagerResidentParking.State.PARKED, parking.state());
        assertFalse(parking.active());
        assertTrue(this.core.actors.snapshots.containsKey(stranger));
        assertEquals(2, roster.size());

        this.live(baker);
        assertEquals(1, parking.tick());
        assertFalse(this.core.actors.byOwnerKey(baker.owner().ownerKey()).succeeded());
        assertEquals(VillagerResidentParking.State.PARKED, this.parking(directory, roster).state());

        assertTrue(parking.unpark());
        assertFalse(parking.unpark());
        parking.tick();
        assertEquals(2, this.core.mannequins.submissions.size());
        final EnsureMannequinRequest restored = this.core.mannequins.submissions.getFirst();
        assertEquals(baker.owner().ownerKey(), restored.ownerKey());
        assertEquals("Ada", restored.presentation().displayName());
        assertEquals(2, parking.restoringCount());
        assertEquals(VillagerResidentParking.State.RESTORING, parking.state());

        for (ActorSpawnRequestId requestId : List.copyOf(this.core.mannequins.requests.keySet())) {
            this.core.mannequins.complete(requestId);
        }
        parking.tick();
        assertTrue(parking.active());
        assertEquals(baker.actorId(), this.core.actors.byOwnerKey(baker.owner().ownerKey()).value().orElseThrow().actorId());
        assertEquals(VillagerResidentParking.State.ACTIVE, this.parking(directory, roster).state());
    }

    @Test
    void aParkKeepsWhatResidentsCarryAndTheUnparkGivesItBack(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident baker = this.resident(4, "baker", "Ada");
        final VillagerResident guard = this.resident(6, "guard", "Rhys");
        roster.put(baker);
        roster.put(guard);
        this.live(baker);
        this.live(guard);
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 12);
        this.core.inventory.carry(baker.actorId(), "minecraft:iron_axe", 1);
        this.core.inventory.held.put(baker.actorId(), new ai.epic.core.api.inventory.ItemKey("minecraft:iron_axe"));

        this.parking(directory, roster).park(List::of);
        final Path file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        assertEquals(List.of(baker.identityId()), VillagerParkedInventories.load(file).identities(), "the guard carried nothing");

        // A restart while parked: the file, not memory, gives the inventory back.
        final VillagerResidentParking restarted = this.parking(directory, roster);
        assertTrue(restarted.unpark());
        restarted.tick();
        assertTrue(this.core.mannequins.loadouts.isEmpty(), "nothing is given before the body is back");
        for (ActorSpawnRequestId requestId : List.copyOf(this.core.mannequins.requests.keySet())) {
            this.core.mannequins.complete(requestId);
        }
        restarted.tick();
        assertTrue(restarted.active());
        final ai.epic.core.api.inventory.Loadout given = this.core.mannequins.loadouts.get(baker.owner().ownerKey());
        assertEquals("minecraft:iron_axe", given.equipment().get(ai.epic.core.api.inventory.EquipmentSlot.MAIN_HAND).key().value());
        assertEquals(List.of("minecraft:bread x12"), given.minimumInventory().stream()
            .map(stack -> stack.key().value() + " x" + stack.amount()).toList(), "the axe in hand is not counted twice");
        assertFalse(this.core.mannequins.loadouts.containsKey(guard.owner().ownerKey()));
        assertTrue(VillagerParkedInventories.load(file).identities().isEmpty(), "given back, so forgotten");
    }

    @Test
    void twoRefusedLoadoutsKeepTheExactInventoryAcrossRestart(@TempDir final Path directory,
                                                              final VillagerDatabase database) throws IOException {
        final var roster = VillagerResidentRoster.load(database);
        final var baker = this.resident(4, "baker", "Ada");
        roster.put(baker);
        this.live(baker);
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 12);
        this.core.inventory.carry(baker.actorId(), "minecraft:iron_axe", 1);
        this.core.inventory.held.put(baker.actorId(), new ai.epic.core.api.inventory.ItemKey("minecraft:iron_axe"));

        final var parking = this.parking(directory, roster);
        final var parked = parking.park(List::of);
        assertTrue(parked.listingComplete());
        assertEquals(1, parked.removed());
        assertEquals(0, parked.failed());
        final var file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        final var before = VillagerParkedInventories.load(file).entry(baker.identityId()).orElseThrow();
        this.core.mannequins.loadoutRefusals = 2;
        assertTrue(parking.unpark());
        parking.tick();
        for (var request : List.copyOf(this.core.mannequins.requests.keySet())) {
            this.core.mannequins.complete(request);
        }
        parking.tick();
        parking.tick();

        final var retained = VillagerParkedInventories.load(file).entry(baker.identityId()).orElseThrow();
        assertEquals(2, retained.attempts());
        assertEquals(before.carried(), retained.carried());
        assertEquals(before.equipment(), retained.equipment());
        assertEquals(0, this.core.mannequins.loadoutRefusals);
        final var reopened = this.parking(directory, roster);
        assertEquals(0, reopened.tick());
        final var report = reopened.inventoryStatus();
        assertEquals(2, report.size());
        assertTrue(report.getLast().startsWith(baker.identityId().toString()));
        assertTrue(report.getLast().contains("attempts=2 status=held details=recorded"));
        assertTrue(report.getLast().contains("minecraft:iron_axe x1"));
        assertTrue(this.core.mannequins.loadouts.isEmpty(), "an uncertain inventory is not automatically replayed");
    }

    @Test
    void anInterruptedApplyStaysOnDiskAndCannotReplay(@TempDir final Path directory,
                                                      final VillagerDatabase database) throws IOException {
        final var roster = VillagerResidentRoster.load(database);
        final var resident = this.resident(4, "baker", "Ada");
        roster.put(resident);
        this.live(resident);
        this.core.inventory.carry(resident.actorId(), "minecraft:bread", 12);
        final var file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        final var kept = VillagerParkedInventories.load(file);
        kept.keep(resident.identityId(), resident.identityName(), this.core.inventory.snapshot(resident.actorId()).value().orElseThrow());
        kept.beginApply(resident.identityId());

        final var parking = this.parking(directory, roster);
        assertEquals(0, parking.tick());
        assertTrue(this.core.mannequins.loadouts.isEmpty());
        assertTrue(parking.inventoryStatus().getLast().contains("status=review"));
        assertEquals(kept.entry(resident.identityId()), VillagerParkedInventories.load(file).entry(resident.identityId()));
    }

    @Test
    void aRestoreDoesNotOverwriteNewEquipment(@TempDir final Path directory,
                                              final VillagerDatabase database) throws IOException {
        final var roster = VillagerResidentRoster.load(database);
        final var resident = this.resident(4, "baker", "Ada");
        roster.put(resident);
        this.live(resident);
        final var file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        final var before = VillagerParkedInventories.load(file);
        this.core.inventory.carry(resident.actorId(), "minecraft:bread", 12);
        before.keep(resident.identityId(), resident.identityName(), this.core.inventory.snapshot(resident.actorId()).value().orElseThrow());
        before.save();
        this.core.inventory.carry(resident.actorId(), "minecraft:iron_axe", 1);
        this.core.inventory.held.put(resident.actorId(), new ai.epic.core.api.inventory.ItemKey("minecraft:iron_axe"));

        final var parking = this.parking(directory, roster);
        parking.tick();
        parking.tick();
        assertTrue(this.core.mannequins.loadouts.isEmpty());
        assertEquals(2, VillagerParkedInventories.load(file).entry(resident.identityId()).orElseThrow().attempts());
        assertEquals(1, this.core.inventory.count(resident.actorId(), "minecraft:iron_axe"));
    }

    @Test
    void aNewInventoryAndAnUnresolvedRestoreCannotBeParkedAsOne(@TempDir final Path directory,
                                                                 final VillagerDatabase database) throws IOException {
        final var roster = VillagerResidentRoster.load(database);
        final var resident = this.resident(4, "baker", "Ada");
        roster.put(resident);
        this.live(resident);
        this.core.inventory.carry(resident.actorId(), "minecraft:bread", 12);
        final var file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        final var kept = VillagerParkedInventories.load(file);
        kept.keep(resident.identityId(), resident.identityName(), this.core.inventory.snapshot(resident.actorId()).value().orElseThrow());
        kept.refused(resident.identityId());
        kept.refused(resident.identityId());
        kept.save();
        final var old = kept.entry(resident.identityId()).orElseThrow();
        this.core.inventory.carry(resident.actorId(), "minecraft:iron_axe", 1);
        final var parking = this.parking(directory, roster);

        assertThrows(IOException.class, () -> parking.park(List::of));
        assertTrue(parking.active());
        assertTrue(this.core.actors.byOwnerKey(resident.owner().ownerKey()).succeeded());
        assertEquals(1, this.core.inventory.count(resident.actorId(), "minecraft:iron_axe"));
        assertEquals(old, VillagerParkedInventories.load(file).entry(resident.identityId()).orElseThrow());
    }

    @Test
    void aKeptInventoryWhoseCharacterLeftTheRosterIsDropped(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident baker = this.resident(4, "baker", "Ada");
        roster.put(baker);
        this.live(baker);
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 12);
        final VillagerResidentParking parking = this.parking(directory, roster);
        parking.park(List::of);
        roster.remove(baker.owner().bedSlotKey());
        assertTrue(parking.unpark());
        parking.tick();
        assertTrue(parking.active());
        parking.tick();
        assertTrue(VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME)).identities().isEmpty());
        assertTrue(this.core.mannequins.loadouts.isEmpty());
    }

    @Test
    void anUnparkPutsEachResidentWhereItStoodAndKeepsItsHealthAndHungerOnRecord(
        @TempDir final Path directory, final VillagerDatabase database
    ) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident miner = this.resident(4, "miner", "Ida");
        roster.put(miner);
        final ai.epic.core.api.WorldPosition stood = VillagerCoreApiFixture.position(40.5D, 31.0D, -12.5D);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(miner.actorId(), miner.owner().ownerKey(), stood, true, UUID.randomUUID()));
        this.core.state.health.put(miner.actorId(), 13.0D);
        this.core.state.food.put(miner.actorId(), 5);
        // Burning, short of breath and poisoned (Core API 2.119): none of it is put out, given back or cured.
        this.core.state.fire.put(miner.actorId(), 60);
        this.core.state.air.put(miner.actorId(), 120);
        this.core.state.effects.put(miner.actorId(), List.of(new ai.epic.core.api.state.StatusEffectSnapshot(
            "minecraft:poison", 0, java.time.Duration.ofSeconds(5), false, true)));

        this.parking(directory, roster).park(List::of);
        final VillagerParkedBodies.Body kept = VillagerParkedBodies.load(directory.resolve(VillagerParkedBodies.FILE_NAME))
            .entry(miner.identityId()).orElseThrow();
        assertEquals(stood, kept.place());
        assertEquals(13.0D, kept.vitals().orElseThrow().health());
        assertEquals(5, kept.vitals().orElseThrow().food());

        // A restart while parked: the file puts it back on the very spot it stood, not at its bed.
        final VillagerResidentParking restarted = this.parking(directory, roster);
        assertTrue(restarted.unpark());
        restarted.tick();
        final EnsureMannequinRequest exact = this.core.mannequins.submissions.getLast();
        assertEquals(stood, exact.anchoredSpawn());
        assertEquals(ai.epic.core.api.mannequin.MannequinSpawnPlacement.EXACT_STANCE, exact.spawnPlacement());
        final ai.epic.core.api.mannequin.MannequinBodyState asParked = new ai.epic.core.api.mannequin.MannequinBodyState(13.0D, 0.0D, 5, 0.0F, 0.0F,
            60, 120, List.of(new ai.epic.core.api.mannequin.MannequinEffect("minecraft:poison", 0, 100, false)));
        assertEquals(java.util.Optional.of(asParked), exact.bodyState(), "neither healed, fed, put out nor cured");

        // Core finds no stance on that spot: asked again near it, never at the bed.
        this.core.mannequins.fail(this.core.mannequins.requests.keySet().iterator().next(), VillagerResidentProvisioner.EXACT_STANCE_UNSAFE);
        restarted.tick();
        assertEquals(2, this.core.mannequins.submissions.size());
        final EnsureMannequinRequest near = this.core.mannequins.submissions.getLast();
        assertEquals(stood, near.anchoredSpawn());
        assertEquals(ai.epic.core.api.mannequin.MannequinSpawnPlacement.SAFE_NEAR_ANCHOR, near.spawnPlacement());
        assertEquals(java.util.Optional.of(asParked), near.bodyState());

        this.core.mannequins.complete(List.copyOf(this.core.mannequins.requests.keySet()).getLast());
        restarted.tick();
        assertTrue(restarted.active());
        assertTrue(VillagerParkedBodies.load(directory.resolve(VillagerParkedBodies.FILE_NAME)).identities().isEmpty(),
            "back, so forgotten");
    }

    @Test
    void unreadableBoundInventoryStopsTheWholeParkBeforeAnyRemoval(@TempDir final Path directory,
                                                                    final VillagerDatabase database) throws IOException {
        final var roster = VillagerResidentRoster.load(database);
        final var baker = this.resident(4, "baker", "Ada");
        final var guest = this.resident(6, "farmer", "Hal");
        roster.put(baker);
        roster.put(guest);
        this.live(baker);
        this.live(guest);
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 12);
        this.core.inventory.carry(guest.actorId(), "minecraft:iron_axe", 1);
        this.core.inventory.unreadable.add(guest.actorId());
        final var parking = this.parking(directory, roster);

        assertThrows(IOException.class, () -> parking.park(() -> {
            throw new AssertionError("no live work may be stopped after an incomplete capture");
        }));

        assertTrue(parking.active());
        assertTrue(this.core.actors.byOwnerKey(baker.owner().ownerKey()).succeeded());
        assertTrue(this.core.actors.byOwnerKey(guest.owner().ownerKey()).succeeded());
        assertFalse(Files.exists(directory.resolve(VillagerParkedInventories.FILE_NAME)));
        this.core.inventory.unreadable.remove(guest.actorId());
        assertEquals(1, this.core.inventory.count(guest.actorId(), "minecraft:iron_axe"));
    }

    @Test
    void unreadableCapsuleOrMissingSimulatedPositionKeepsEveryActor(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident baker = this.resident(4, "baker", "Ada");
        final VillagerResident guest = this.resident(6, "farmer", "Hal");
        roster.put(baker);
        roster.put(guest);
        this.live(baker);
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 12);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(guest.actorId(), guest.owner().ownerKey(), null,
            false, UUID.randomUUID(), ActorLifecycleState.SIMULATED, ActorChunkResidencyPolicy.CORE_TICKETS));
        final VillagerResidentParking parking = this.parking(directory, roster);
        final var stash = this.core.inventory.snapshot(guest.actorId()).value().orElseThrow();
        this.core.inventory.unreadable.add(guest.actorId());
        final var road = VillagerCoreApiFixture.position(41.5D, 67.0D, 0.5D);
        parking.bodilessPlaces((identity, actor) -> Optional.of(road));
        assertThrows(IOException.class, () -> parking.park(List::of), "Core could not read the capsule");
        this.core.inventory.stored.put(guest.actorId(), stash);
        parking.bodilessPlaces((identity, actor) -> Optional.empty());
        assertThrows(IOException.class, () -> parking.park(List::of), "Core could not locate the traveller");
        assertTrue(parking.active());
        assertTrue(this.core.actors.byOwnerKey(guest.owner().ownerKey()).succeeded());
        assertTrue(this.core.actors.byOwnerKey(baker.owner().ownerKey()).succeeded());
        assertEquals(0, parking.tick(), "a refused park has no outstanding loadouts");
        assertFalse(Files.exists(directory.resolve(VillagerParkedInventories.FILE_NAME)));

        // With a known place and an empty inventory, live-looking defaults still cannot stand in for a capsule's vitals.
        parking.bodilessPlaces((identity, actor) -> Optional.of(road));
        assertThrows(IOException.class, () -> parking.park(List::of));
        this.core.state.hungerUnreadable.add(guest.actorId());
        assertThrows(IOException.class, () -> parking.park(List::of));
        assertTrue(this.core.actors.byOwnerKey(guest.owner().ownerKey()).succeeded());
        assertFalse(Files.exists(directory.resolve(VillagerParkedBodies.FILE_NAME)));
        this.core.state.storedVitals.put(guest.actorId(), new ai.epic.core.api.state.ActorVitalsSnapshot(guest.actorId(),
            true, 13, 20, 0, 7, 1.5f, 0.25f, 0, 300, List.of()));
        parking.bodilessInventories(actor -> { throw new AssertionError("the capsule was readable"); });
        assertEquals(2, parking.park(List::of).removed());
        assertEquals(List.of(baker.identityId()), VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME)).identities());
    }

    @Test
    void aSimulatedTraderWaitsForItsCurrentCapsule(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident trader = this.resident(4, "farmer", "Ada");
        roster.put(trader);
        final var road = VillagerCoreApiFixture.position(41.5D, 67.0D, 0.5D);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(trader.actorId(), trader.owner().ownerKey(), road, false,
            UUID.randomUUID(), ActorLifecycleState.SIMULATED, ActorChunkResidencyPolicy.CORE_TICKETS));
        this.core.inventory.carry(trader.actorId(), "minecraft:bread", 12);
        final var readings = VillagerParkedInventories.inMemory();
        readings.keep(trader.identityId(), trader.identityName(), this.core.inventory.snapshot(trader.actorId()).value().orElseThrow());
        this.core.inventory.unreadable.add(trader.actorId());
        this.core.state.storedVitals.put(trader.actorId(), new ai.epic.core.api.state.ActorVitalsSnapshot(trader.actorId(),
            true, 13, 20, 0, 7, 1.5f, 0.25f, 0, 300, List.of()));
        final var parking = this.parking(directory, roster);
        parking.bodilessInventories(actor -> readings.entry(trader.identityId()));
        assertThrows(IOException.class, () -> parking.park(List::of));
        assertTrue(parking.active());
        assertTrue(this.core.actors.byOwnerKey(trader.owner().ownerKey()).succeeded());

        // Core later exposes a capsule with one meal spent. The old twelve-loaf reading
        // must not be used in either the refused park or the successful retry.
        this.core.inventory.unreadable.remove(trader.actorId());
        this.core.inventory.carry(trader.actorId(), "minecraft:bread", 11);
        var current = this.core.inventory.snapshot(trader.actorId()).value().orElseThrow();
        this.core.inventory.stored.put(trader.actorId(), current);
        this.core.inventory.unreadable.add(trader.actorId());
        assertEquals(1, parking.park(List::of).removed());
        var expected = VillagerParkedInventories.inMemory();
        expected.keep(trader.identityId(), trader.identityName(), current);
        assertEquals(expected.entry(trader.identityId()),
            VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME)).entry(trader.identityId()));
        assertEquals(road, VillagerParkedBodies.load(directory.resolve(VillagerParkedBodies.FILE_NAME)).entry(trader.identityId()).orElseThrow().place());
    }

    @Test
    void refusesAStateFileItCannotTrust(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        assertTrue(this.parking(directory, roster).active());

        Files.writeString(directory.resolve(VillagerResidentParking.FILE_NAME), "schema-version: 1\nstate: sleeping\n");
        assertThrows(IOException.class, () -> this.parking(directory, roster));
        Files.writeString(directory.resolve(VillagerResidentParking.FILE_NAME), "schema-version: 9\nstate: parked\n");
        assertThrows(IOException.class, () -> this.parking(directory, roster));
    }

    private VillagerResidentParking parking(final Path directory, final VillagerResidentRoster roster) throws IOException {
        return VillagerResidentParking.load(
            directory.resolve(VillagerResidentParking.FILE_NAME), this.core.actors, this.core.mannequins, this.core.inventory,
            this.core.state, roster,
            new VillagerResidentProvisioner(this.core.mannequins, this.core.actors, new VillagerResidentPresentation(VillagerSkinCatalog.empty())),
            worldId -> this.world.world(), Logger.getLogger("parking-test")
        );
    }

    private VillagerResident resident(final int bedX, final String profession, final String name) {
        return new VillagerResident(
            new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, profession, "male"),
            UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L
        );
    }

    private void live(final VillagerResident resident) {
        this.core.actors.register(VillagerCoreApiFixture.snapshot(
            resident.actorId(), resident.owner().ownerKey(), VillagerCoreApiFixture.position(resident.owner().bedX(), 64, 0),
            true, UUID.randomUUID()
        ));
    }
}
