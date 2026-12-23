package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.perception.HostileSighting;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for how {@link VillagerReplacementCoordinator} puts back a living resident Core has no actor for, one with a bed
 * of its own: the state of that bed never costs it its roster row, though it still costs a dead one its successor. While the
 * bed is a player's respawn point the resident waits, also in an unloaded chunk and for a respawn point set at the last
 * moment; above a buried bed it comes back on dry ground. The dead, and guests without a bed, are tested in
 * {@link VillagerReplacementCoordinatorTest}.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPutBackTest {
    private static final int BED_X = 4;
    private static final int SURFACE_Y = 64;
    private static final int BURIED_Y = 33;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final List<Location> respawnPoints = new ArrayList<>();
    private long now = 1L;
    private VillagerResidentRoster roster;
    private VillagerReplacementCoordinator coordinator;

    @BeforeEach
    void aSafeDawn(final VillagerDatabase database) throws IOException {
        this.core.perception.hostiles = List.of();
        this.world.time(23_600L);
        this.roster = VillagerResidentRoster.load(database);
        this.coordinator = new VillagerReplacementCoordinator(Logger.getLogger("test"), this.core.actors, this.roster,
            new VillagerResidentDirectory(), new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(this.core.mannequins, this.core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> this.world.world(), () -> 1L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(() -> List.copyOf(this.respawnPoints), () -> this.now), this.core.survey, this.core.perception, Map.of());
    }

    @Test
    void aPlayersBedHoldsItAndDoesNotCostItsRow() throws IOException {
        final VillagerResident russell = this.resident(SURFACE_Y, "merchant", "Russell");
        this.aPlayerSleepsThere();
        assertTrue(this.coordinator.recordBodyMissing(russell.actorId(), "the road").orElseThrow().accepted(), "the roster alone knows his actor");

        this.world.unloadedChunks.add("0,0");
        this.heldBy("put_back_place_claimed", russell);
        assertTrue(this.core.survey.retains.isEmpty(), "nothing is loaded for a bed that is a player's");
        this.world.unloadedChunks.clear();
        this.heldBy("put_back_place_claimed", russell);

        this.thePlayerMovesAway();
        this.comesBack(russell);
        assertEquals(russell.owner().ownerKey(), this.core.mannequins.submissions.getFirst().ownerKey());
    }

    @Test
    void aRespawnPointSetAtTheLastMomentHoldsItToo() throws IOException {
        final VillagerResident russell = this.resident(SURFACE_Y, "merchant", "Russell");
        this.coordinator.putBack(russell, "its lists any more");
        this.core.perception.hostiles = List.of(new HostileSighting(UUID.randomUUID(), "minecraft:zombie",
            VillagerWorldPositions.blockCenter(this.world.world(), BED_X, SURFACE_Y, 0)));
        this.heldBy("replacement_hostile_near_bed", russell);

        this.core.perception.hostiles = List.of();
        this.aPlayerSleepsThere(); // after the respawn points were read, and they are not due to be read again
        this.heldBy("put_back_place_claimed", russell);
    }

    @Test
    void aDeadOneIsNotReplacedInAPlayersBed() throws IOException {
        final VillagerResident russell = this.resident(SURFACE_Y, "merchant", "Russell");
        this.core.actors.register(VillagerCoreApiFixture.snapshot(russell.actorId(), russell.owner().ownerKey(), null, false, UUID.randomUUID()));
        assertTrue(this.coordinator.recordDeath(russell.actorId(), "drown").orElseThrow().accepted());
        this.aPlayerSleepsThere();

        assertEquals("replacement_bed_retired", this.coordinator.forceOne().code());
        assertTrue(this.roster.all().isEmpty(), "as before: the bed keeps no resident");
        assertTrue(this.core.mannequins.submissions.isEmpty());
    }

    @Test
    void aBuriedBedBringsItBackOnDryGroundAboveIt() throws IOException {
        final VillagerResident irene = this.resident(BURIED_Y, "miner", "Irene");
        this.world.set(BED_X, SURFACE_Y, 0, Material.WATER);
        assertTrue(this.coordinator.putBack(irene, "its lists any more").orElseThrow().accepted());
        this.heldBy("put_back_ground_unavailable", irene);

        this.world.set(BED_X, SURFACE_Y, 0, Material.STONE);
        this.comesBack(irene);
        assertEquals(VillagerWorldPositions.blockCenter(this.world.world(), BED_X, SURFACE_Y + 1, 0),
            this.core.mannequins.submissions.getFirst().anchoredSpawn());
    }

    private VillagerResident resident(final int bedY, final String role, final String name) throws IOException {
        this.world.set(BED_X, bedY, 0, Material.RED_BED);
        final VillagerResident resident = new VillagerResident(new VillageBedOwnerKey(this.world.worldId(), BED_X, bedY, 0, role, "female"),
            UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 7L);
        this.roster.put(resident);
        return resident;
    }

    private void aPlayerSleepsThere() {
        this.respawnPoints.add(this.world.location(BED_X + 0.5D, SURFACE_Y, 0.5D));
    }

    private void thePlayerMovesAway() {
        this.respawnPoints.clear();
        this.now += VillagerPlayerBedClaims.REFRESH_MILLIS;
    }

    /** Runs one pass at dawn in which nobody is asked for, and checks the reason it leaves and that the resident stays. */
    private void heldBy(final String code, final VillagerResident resident) {
        assertEquals("idle", this.coordinator.tick().code());
        assertTrue(this.core.mannequins.requests.isEmpty());
        assertEquals(code, this.coordinator.lastAdmissionRefusal(resident.bedSlotKey()).orElseThrow().split(":", 2)[0]);
        assertEquals(List.of(resident), this.roster.all(), "it is not given up");
        assertTrue(this.coordinator.debtAt(resident.bedSlotKey()).orElseThrow().restore(), "and it is still owed its return");
    }

    /** Has Core make its body, and checks that the same character lives at the bed and nothing is owed any more. */
    private void comesBack(final VillagerResident resident) {
        assertEquals("replacement_provision_pending", this.coordinator.tick().code());
        this.core.mannequins.complete(this.core.mannequins.requests.keySet().iterator().next());
        assertEquals("replacement_ready", this.coordinator.tick().code());
        assertEquals(List.of(resident), this.roster.all());
        assertTrue(this.coordinator.debtAt(resident.bedSlotKey()).isEmpty());
    }
}
