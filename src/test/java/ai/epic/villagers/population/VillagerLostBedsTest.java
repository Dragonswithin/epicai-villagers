package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests {@link VillagerLostBeds} and the roster's bed move: a resident whose bed block is gone takes the nearest
 * free bed as the same character in the same Core actor, the move survives a reload, a resident with a bed is left
 * alone, and a bed another resident or a pending replacement holds, a missing free bed and a Core refusal leave it
 * a guest in its old slot. One Core has no actor for keeps its slot, and no bed is looked for until it is back.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerLostBedsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final List<Location> scanned = new ArrayList<>();
    private final Set<String> reserved = new HashSet<>();
    private final List<String> removed = new ArrayList<>();

    private VillageBedOwnerKey resident(final VillagerResidentRoster roster, final int x, final String name, final boolean bedStands)
        throws Exception {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(this.world.worldId(), x, 64, 0, "farmer", "female");
        if (bedStands) {
            this.world.set(x, 64, 0, Material.RED_BED);
        }
        this.core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()));
        roster.put(new VillagerResident(owner, UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L));
        return owner;
    }

    private Location freeBed(final int x) {
        this.world.set(x, 64, 0, Material.RED_BED);
        final Location bed = this.world.location(x, 64, 0);
        this.scanned.add(bed);
        return bed;
    }

    private VillagerLostBeds lostBeds(final VillagerResidentRoster roster) {
        roster.attach(new VillagerResidentObserver() {
            @Override public void residentRecorded(final VillagerResident recorded) { }
            @Override public void residentDied(final VillagerResident deceased, final String cause) { }
            @Override public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) { }
            @Override public void residentRemoved(final VillagerResident resident) { VillagerLostBedsTest.this.removed.add(resident.identityName()); }
        });
        return new VillagerLostBeds(this.core.actors, roster, (w, center) -> List.copyOf(this.scanned), id -> this.world.world(),
            () -> this.reserved, Logger.getLogger("test"));
    }

    @Test
    void aResidentWhoseBedIsGoneTakesTheNearestFreeBedAsTheSameCharacterAndBody(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey lost = this.resident(roster, 0, "Ada", false);
        final VillageBedOwnerKey kept = this.resident(roster, 4, "Bea", true);
        final UUID identity = roster.byOwner(lost).orElseThrow().identityId();
        this.freeBed(30);
        this.freeBed(10);
        final VillagerLostBeds beds = this.lostBeds(roster);
        final List<String> left = new ArrayList<>();
        beds.onLeft(left::add);
        assertEquals(List.of("Ada"), beds.bedless().stream().map(VillagerResident::identityName).toList());

        final VillagerResident moved = beds.tick().orElseThrow();

        assertEquals(10, moved.owner().bedX(), "the nearer free bed");
        assertEquals(List.of(lost.bedSlotKey()), left, "the slot it left is told, so a guest's place ends");
        assertEquals(identity, moved.identityId());
        assertEquals(lost.actorId(), moved.actorId(), "the same Core actor, which its new bed's key does not derive");
        assertTrue(moved.moved());
        assertEquals(List.of(moved.owner().ownerKey()), this.core.actors.rekeys);
        assertTrue(roster.byOwner(lost).isEmpty());
        assertTrue(roster.byOwner(kept).isPresent());
        assertTrue(this.removed.isEmpty(), "a move removes nobody");
        assertTrue(beds.bedless().isEmpty());
        assertTrue(beds.tick().isEmpty(), "everyone has a bed now");
        final VillagerResident reloaded = VillagerResidentRoster.load(database).byOwner(moved.owner()).orElseThrow();
        assertEquals(lost.actorId(), reloaded.actorId(), "its body's id is kept across a restart");
        assertEquals("Ada", reloaded.identityName());
    }

    @Test
    void aBedlessResidentStaysAGuestWhileNoBedIsFreeOrCoreRefuses(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey lost = this.resident(roster, 0, "Ada", false);
        final VillageBedOwnerKey neighbour = this.resident(roster, 4, "Bea", true);
        this.scanned.add(this.world.location(4, 64, 0));
        final VillagerLostBeds beds = this.lostBeds(roster);
        assertTrue(beds.tick().isEmpty(), "a bed a resident has is not free");
        final Location near = this.freeBed(40);
        final Location far = this.world.location(400, 64, 0);
        assertEquals(List.of(far), beds.keptForTheBedless((w, center) -> List.of(near, far)).find(this.world.world(), near),
            "a free bed within a bedless resident's reach is kept from new characters");
        this.scanned.remove(near);
        this.world.set(40, 64, 0, Material.AIR);
        final Location pending = this.freeBed(12);
        this.reserved.add(VillagerPhysicalBedScanner.bedSlotKey(pending));
        assertTrue(beds.tick().isEmpty(), "nor is one held for a replacement");
        this.reserved.clear();
        this.core.actors.rekeyFails = true;
        assertTrue(beds.tick().isEmpty());
        assertTrue(roster.byOwner(lost).isPresent(), "refused by Core, it keeps its old slot");
        assertFalse(roster.byOwner(lost).orElseThrow().moved());
        this.core.actors.rekeyFails = false;
        assertEquals(12, beds.tick().orElseThrow().owner().bedX());
        assertTrue(roster.byOwner(neighbour).isPresent());
    }

    @Test
    void oneCoreHasNoActorForKeepsItsSlotAndLooksForNoBedUntilItIsBack(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey lost = this.resident(roster, 0, "Ada", false);
        final Location free = this.freeBed(12);
        final int[] scans = {0};
        final VillagerLostBeds beds = new VillagerLostBeds(this.core.actors, roster, (w, center) -> {
            scans[0]++;
            return List.copyOf(this.scanned);
        }, id -> this.world.world(), () -> this.reserved, Logger.getLogger("test"));
        final var body = this.core.actors.snapshots.remove(lost.actorId());

        assertTrue(beds.tick().isEmpty());
        assertTrue(beds.tick().isEmpty());
        assertEquals(0, scans[0], "there is nobody to move, so nothing is scanned");
        assertTrue(roster.byOwner(lost).isPresent());
        assertTrue(beds.keptForTheBedless((w, center) -> List.of(free)).find(this.world.world(), free).isEmpty(),
            "but the bed is kept for it");

        this.core.actors.register(body);
        assertEquals(12, beds.tick().orElseThrow().owner().bedX());
        assertEquals(1, scans[0]);
    }
}
