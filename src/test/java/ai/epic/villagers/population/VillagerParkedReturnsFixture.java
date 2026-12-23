package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSpawnState;
import ai.epic.core.api.inventory.Loadout;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * The village that {@link VillagerParkedReturnsTest} and {@link VillagerHomeAfterAnHourTest} park: {@link VillagerResidentParking}
 * with its {@link VillagerParkedReturns}, {@link VillagerLostResidents}, {@link VillagerReplacementCoordinator} and
 * {@link VillagerPopulationCoordinator} over one roster, one Core double and the files they keep, wired and passed as
 * {@code ai.epic.villagers.runtime.VillagerRuntimeHost} does with a player near.
 *
 * <p>Each test gets a new one with two residents. A test moves {@link #now} and has {@link Villages#pass} run, answers for Core
 * what it is {@link #asked}, and {@link #restart}s the server over the same files.</p>
 */
@ExtendWith(VillagerTestDatabase.class)
abstract class VillagerParkedReturnsFixture {
    /** Where Ada stands when everyone is parked. */
    static final WorldPosition CAVE = VillagerCoreApiFixture.position(40.5D, 31.0D, -12.5D);
    static final String NO_ROOM = "safe_spawn_unavailable";
    static final long FIRST_PAUSE = VillagerParkingStore.FIRST_PAUSE_MILLIS;
    private static final long NOON = 6_000L;

    final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    final VillagerWorldFixture world = new VillagerWorldFixture();
    final List<Location> beds = new ArrayList<>();
    /** Where players come back to life. */
    final List<Location> respawnPoints = new ArrayList<>();
    final List<String> logged = new ArrayList<>();
    private final Logger logger = Logger.getAnonymousLogger();
    long now = 1_766_400_000_000L;
    boolean worldLoaded = true;
    Villages villages;
    VillagerResident ada;
    VillagerResident rhys;

    /** At noon Ada, a hurt and hungry farmer, stands in a cave with bread; Rhys, a guard, stands at his bed. Both beds are intact. */
    @BeforeEach
    void settle(@TempDir final Path directory, final VillagerDatabase database) throws IOException {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { VillagerParkedReturnsFixture.this.logged.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        this.core.perception.hostiles = List.of();
        this.world.time(NOON);
        this.villages = new Villages(directory, database);
        this.ada = this.settle(4, "farmer", "Ada", CAVE);
        this.rhys = this.settle(6, "guard", "Rhys", VillagerCoreApiFixture.position(6.5D, 64.0D, 0.5D));
        this.core.inventory.carry(this.ada.actorId(), "minecraft:bread", 12);
        this.core.state.health.put(this.ada.actorId(), 13.0D);
        this.core.state.food.put(this.ada.actorId(), 5);
    }

    /** Parks everyone, starts the unpark and has Core asked for each. */
    void parkAndUnpark() throws IOException {
        this.villages.parking.park(List::of);
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
    }

    /** Core finds no stance on the very spot, and then refuses the try near it as well. */
    void refuse(final VillagerResident resident, final String code) {
        this.core.mannequins.fail(this.asked(resident).orElseThrow(), VillagerResidentProvisioner.EXACT_STANCE_UNSAFE);
        this.villages.pass();
        this.core.mannequins.fail(this.asked(resident).orElseThrow(), code);
        this.villages.pass();
    }

    /** Stops the server and starts it again: Core keeps its actors and forgets its requests, the owners read their files. */
    void restart() throws IOException {
        this.villages.parking.stop();
        this.core.mannequins.requests.clear();
        this.core.mannequins.statuses.clear();
        this.villages = new Villages(this.villages.directory, this.villages.database);
    }

    VillagerResident settle(final int bedX, final String profession, final String name, final WorldPosition stands) throws IOException {
        final VillagerResident resident = new VillagerResident(new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, profession, "female"),
            UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L);
        this.world.set(bedX, 64, 0, Material.RED_BED);
        this.beds.add(this.world.location(bedX, 64, 0));
        this.villages.roster.put(resident);
        this.stands(resident, stands);
        return resident;
    }

    void stands(final VillagerResident resident, final WorldPosition place) {
        this.core.actors.register(VillagerCoreApiFixture.snapshot(resident.actorId(), resident.owner().ownerKey(), place, true, UUID.randomUUID()));
    }

    /** @return the request for a resident Core has not answered yet */
    Optional<ActorSpawnRequestId> asked(final VillagerResident resident) {
        return this.core.mannequins.requests.entrySet().stream()
            .filter(request -> request.getValue().ownerKey().equals(resident.owner().ownerKey()))
            .map(Map.Entry::getKey)
            .filter(request -> this.core.mannequins.statuses.get(request).state() == ActorSpawnState.QUEUED)
            .findFirst();
    }

    /** @return the supplies Core was told to give a resident */
    List<String> given(final VillagerResident resident) {
        final Loadout loadout = this.core.mannequins.loadouts.get(resident.owner().ownerKey());
        return loadout == null ? List.of() : loadout.minimumInventory().stream().map(stack -> stack.key().value() + " x" + stack.amount()).toList();
    }

    VillagerParkedInventories kept() throws IOException {
        return VillagerParkedInventories.load(this.villages.directory.resolve(VillagerParkedInventories.FILE_NAME));
    }

    VillagerParkedBodies bodies() throws IOException {
        return VillagerParkedBodies.load(this.villages.directory.resolve(VillagerParkedBodies.FILE_NAME));
    }

    private World world(final UUID worldId) {
        return this.worldLoaded && worldId.equals(this.world.worldId()) ? this.world.world() : null;
    }

    /** The owners as a server start makes them over the files in one folder, wired and passed as the host does. */
    final class Villages {
        final Path directory;
        final VillagerDatabase database;
        final VillagerResidentRoster roster;
        final VillagerResidentParking parking;
        final VillagerReplacementCoordinator replacements;
        final VillagerPopulationCoordinator population;
        private final VillagerLostResidents lost;
        private long tick;

        private Villages(final Path directory, final VillagerDatabase database) throws IOException {
            final VillagerParkedReturnsFixture test = VillagerParkedReturnsFixture.this;
            final VillagerResidentProvisioner provisioner = new VillagerResidentProvisioner(
                test.core.mannequins, test.core.actors, VillagerResidentPresentation.withoutSkins());
            this.directory = directory;
            this.database = database;
            this.roster = VillagerResidentRoster.load(database);
            this.parking = VillagerResidentParking.load(directory.resolve(VillagerResidentParking.FILE_NAME), test.core.actors,
                test.core.mannequins, test.core.inventory, test.core.state, this.roster, provisioner, test::world, test.logger);
            final VillagerPlayerBedClaims claims = new VillagerPlayerBedClaims(() -> List.copyOf(test.respawnPoints), () -> test.now);
            final VillagerReplacementDebtStore debts = new VillagerReplacementDebtStore(database);
            this.replacements = new VillagerReplacementCoordinator(test.logger, test.core.actors, this.roster, new VillagerResidentDirectory(),
                debts, provisioner, new VillagerIdentityNameCatalog(), test::world, () -> test.now, VillagerResidentObserver.NONE,
                claims, test.core.survey, test.core.perception, debts.load());
            final VillagerPopulationProvisionStore provisions =
                new VillagerPopulationProvisionStore(directory.resolve(VillagerPopulationProvisionStore.FILE_NAME));
            this.population = new VillagerPopulationCoordinator(test.core.actors, VillagerReplacementStateView.of(this.replacements), this.roster,
                provisions, provisioner, new VillagerPopulationIdentityPolicy(), (ignoredWorld, ignoredCenter) -> List.copyOf(test.beds),
                new VillagerPopulationCoordinator.VillageCenters() {
                    @Override public void start() { }
                    @Override public void stop() { }
                    @Override public List<Location> centers() { return List.of(); }
                }, test::world, aPlayerIsNear -> true, () -> test.now, test.logger, provisions.load());
            this.lost = new VillagerLostResidents(test.core.actors, this.roster, resident -> this.parking.bringsBack(resident.identityId())
                || this.replacements.debtAt(resident.bedSlotKey()).isPresent() || this.population.provisioning(resident.owner()),
                resident -> this.replacements.putBack(resident, "its lists any more"));
            this.parking.replacementDebts(this.replacements::debtAt);
            this.parking.claimedBeds((world, bed) -> claims.claimed(world, bed.bedX(), bed.bedY(), bed.bedZ()));
            this.parking.clock(() -> test.now);
        }

        /** One pass of the host, which runs these owners every 100 ticks. */
        void pass() {
            this.tick += 100L;
            if (!this.parking.active()) {
                this.parking.tick();
                return;
            }
            this.parking.tick();
            this.lost.tick(this.tick);
            final VillagerReplacementSummary replacement = this.replacements.tick();
            this.population.tick(replacement.attempted() == 0);
        }
    }
}
