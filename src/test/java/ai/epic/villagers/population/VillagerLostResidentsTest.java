package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerLostResidents}: a resident Core's complete listing has no actor for is handed over once its
 * time is up, and again only after the same time; one that is back, one another owner follows and an incomplete listing start
 * nothing; and with the real {@link VillagerReplacementCoordinator} it comes back at a dawn as the same character.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerLostResidentsTest {
    private static final long LOST_AFTER = VillagerLostResidents.LOST_AFTER_TICKS;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Set<VillagerResident> followed = new HashSet<>();
    private final List<String> lost = new ArrayList<>();
    private VillagerResidentRoster roster;
    private VillagerResident ada;
    private VillagerResident rhys;
    private VillagerLostResidents watch;

    @BeforeEach
    void twoResidents(final VillagerDatabase database) throws IOException {
        this.roster = VillagerResidentRoster.load(database);
        this.ada = this.resident(4, "Ada");
        this.rhys = this.resident(6, "Rhys");
        this.watch = new VillagerLostResidents(this.core.actors, this.roster, this.followed::contains,
            resident -> this.lost.add(resident.identityName()));
    }

    @Test
    void oneCoreListsNoLongerIsHandedOverOnceItsTimeIsUp() {
        this.watch.tick(100L);
        this.core.actors.snapshots.remove(this.ada.actorId());
        this.watch.tick(200L);
        this.watch.tick(200L + LOST_AFTER - 1L);
        assertEquals(List.of(), this.lost, "an owner that removes an actor removes the roster row a little later");
        this.watch.tick(200L + LOST_AFTER);
        assertEquals(List.of("Ada"), this.lost);
        this.watch.tick(300L + LOST_AFTER);
        assertEquals(List.of("Ada"), this.lost, "not at every pass");
        this.watch.tick(200L + 2L * LOST_AFTER);
        assertEquals(List.of("Ada", "Ada"), this.lost, "but again when nothing came of it");
    }

    @Test
    void oneThatIsBackOrFollowedOrOffTheRosterIsNotLost() throws IOException {
        this.core.actors.snapshots.clear();
        this.watch.tick(0L);
        this.stands(this.ada);
        this.followed.add(this.rhys);
        this.watch.tick(LOST_AFTER);
        assertEquals(List.of(), this.lost);

        this.core.actors.snapshots.clear();
        this.followed.clear();
        this.watch.tick(LOST_AFTER + 100L);
        this.watch.tick(2L * LOST_AFTER);
        assertEquals(List.of(), this.lost, "the time starts over for both");
        this.roster.remove(this.ada.bedSlotKey());
        this.watch.tick(2L * LOST_AFTER + 100L);
        assertEquals(List.of("Rhys"), this.lost);
    }

    @Test
    void anActorWithoutABodyIsNotLostAndAnIncompleteListingSaysNothing() {
        // An unloaded chunk, or a road Core walks without a body: Core still has the actor.
        this.core.actors.register(VillagerCoreApiFixture.snapshot(this.ada.actorId(), this.ada.owner().ownerKey(), null, false, UUID.randomUUID()));
        this.core.actors.listingFails = true;
        this.core.actors.snapshots.remove(this.rhys.actorId());
        this.watch.tick(0L);
        this.watch.tick(LOST_AFTER);
        assertEquals(List.of(), this.lost, "nobody was seen to be missing");
        this.core.actors.listingFails = false;
        this.watch.tick(LOST_AFTER + 100L);
        this.watch.tick(2L * LOST_AFTER + 100L);
        assertEquals(List.of("Rhys"), this.lost);
    }

    @Test
    void theReplacementOwnerPutsItBackAtADawnAsItself(final VillagerDatabase database) {
        this.core.perception.hostiles = List.of();
        final VillagerReplacementCoordinator replacements = VillagerReplacementFixtures.coordinator(
            this.core, this.roster, database, id -> this.world.world(), VillagerResidentObserver.NONE);
        final VillagerLostResidents wired = new VillagerLostResidents(this.core.actors, this.roster,
            resident -> replacements.debtAt(resident.bedSlotKey()).isPresent(), resident -> replacements.putBack(resident, "its lists any more"));
        this.core.actors.snapshots.remove(this.ada.actorId());
        wired.tick(0L);
        wired.tick(LOST_AFTER);
        final VillagerReplacementDebt owed = replacements.debtAt(this.ada.bedSlotKey()).orElseThrow();
        assertTrue(owed.restore(), "the same character, not a new one");
        assertEquals(this.ada.identityId(), owed.replacementId());

        this.world.time(12_000L);
        assertEquals("idle", replacements.tick().code());
        this.world.time(23_600L);
        assertEquals("replacement_provision_pending", replacements.tick().code());
        this.core.mannequins.complete(this.core.mannequins.requests.keySet().iterator().next());
        assertEquals("replacement_ready", replacements.tick().code());
        assertEquals(List.of(this.ada, this.rhys), this.roster.all());
        wired.tick(2L * LOST_AFTER);
        assertEquals(0, replacements.pendingCount());
    }

    private VillagerResident resident(final int bedX, final String name) throws IOException {
        final VillagerResident resident = new VillagerResident(new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, "farmer", "female"),
            UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L);
        this.world.set(bedX, 64, 0, Material.RED_BED);
        this.roster.put(resident);
        this.stands(resident);
        return resident;
    }

    private void stands(final VillagerResident resident) {
        this.core.actors.register(VillagerCoreApiFixture.snapshot(resident.actorId(), resident.owner().ownerKey(),
            VillagerCoreApiFixture.position(resident.owner().bedX() + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()));
    }
}
