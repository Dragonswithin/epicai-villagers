package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link VillagerPopulationCoordinator} capacity fill through the Core API double. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPopulationCoordinatorTest {
    @Test
    void fillsOneMissingBedThroughQueuedEnsureAndRecordsTheResident(
        @TempDir final Path directory,
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        for (int index = 0; index < 10; index++) {
            registerResident(core, world, index, "farmer");
        }
        final List<Location> beds = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            beds.add(world.location(index, 64, 0));
        }
        final Fixture fixture = new Fixture(directory, database, core, world, beds, List.of(), Map.of());

        final VillagerPopulationCoordinator.PopulationSummary submitted = fixture.coordinator.tick(true);

        assertEquals(12, submitted.eligibleBeds());
        assertEquals(10, submitted.reservedBeds());
        assertEquals(2, submitted.missingBeds());
        assertEquals("population_provision_pending", submitted.code());
        assertEquals(1, fixture.coordinator.pendingCount());
        assertEquals(1, core.mannequins.requests.size());
        final ActorSpawnRequestId requestId = core.mannequins.requests.keySet().iterator().next();
        assertEquals(10, VillageBedOwnerKey.parse(
            core.mannequins.requests.get(requestId).ownerKey()
        ).orElseThrow().bedX());

        assertEquals("population_provision_pending", fixture.coordinator.tick(true).code());
        core.mannequins.complete(requestId);
        final VillagerPopulationCoordinator.PopulationSummary ready = fixture.coordinator.tick(true);

        assertEquals("population_ready", ready.code());
        assertEquals(1, ready.spawned());
        assertEquals(0, fixture.coordinator.pendingCount());
        assertEquals(1, fixture.roster.size());
        assertEquals("guard", fixture.roster.all().getFirst().owner().professionId());
        assertEquals(0, VillagerResidentRoster.load(database).size() - 1);
    }

    @Test
    void aBedWhoseResidentIsAwayOnATripIsNeverFilled(@TempDir final Path directory, final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        for (int index = 0; index < 10; index++) {
            registerResident(core, world, index, "farmer");
        }
        final List<Location> beds = new ArrayList<>();
        for (int index = 0; index < 11; index++) {
            beds.add(world.location(index, 64, 0));
        }
        final Fixture fixture = new Fixture(directory, database, core, world, beds, List.of(), Map.of());
        // Core lists no actor for the eleventh bed, but its resident is a trader on the road.
        fixture.coordinator.keepingBedsOf(() -> java.util.Set.of(VillagerPhysicalBedScanner.bedSlotKey(beds.get(10))));

        final VillagerPopulationCoordinator.PopulationSummary observed = fixture.coordinator.tick(true);

        assertEquals(0, observed.missingBeds(), "the bed is taken, whatever Core lists");
        assertEquals(0, fixture.coordinator.pendingCount());
        assertTrue(core.mannequins.requests.isEmpty(), "no second resident is made for it");
    }

    @Test
    void firstPopulatesAnObservedGeneratedVillage(@TempDir final Path directory, final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final Fixture fixture = new Fixture(
            directory, database, core, world,
            List.of(world.location(104, 69, 100)),
            List.of(world.location(100, 70, 100)),
            Map.of()
        );

        final VillagerPopulationCoordinator.PopulationSummary summary = fixture.coordinator.tick(true);

        assertEquals(1, summary.activeVillages());
        assertEquals(1, summary.eligibleBeds());
        assertEquals(1, summary.attempted());
        assertEquals("guard", VillageBedOwnerKey.parse(
            core.mannequins.submissions.getFirst().ownerKey()
        ).orElseThrow().professionId());
    }

    @Test
    void incompleteRegistryListingSkipsThePassInsteadOfProvisioning(
        @TempDir final Path directory,
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        core.actors.listingFails = true;
        final Fixture fixture = new Fixture(
            directory, database, core, world,
            List.of(world.location(104, 69, 100)),
            List.of(world.location(100, 70, 100)),
            Map.of()
        );

        final VillagerPopulationCoordinator.PopulationSummary summary = fixture.coordinator.tick(true);

        assertEquals("actor_registry_unavailable", summary.code());
        assertTrue(core.mannequins.submissions.isEmpty());
    }

    @Test
    void reservesRecordedDeathBedsAndSkipsUnavailablePersistedIntents(
        @TempDir final Path directory,
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        registerResident(core, world, 0, "farmer");
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(),
            new VillageBedOwnerKey(world.worldId(), 1, 64, 0, "forester", "female"),
            VillagerScheduleKind.STANDARD, "Eloise", "Opal", 1_000L, 61_000L, false
        );
        final VillagerPopulationProvision unavailable = new VillagerPopulationProvision(
            UUID.randomUUID(),
            new VillageBedOwnerKey(UUID.randomUUID(), 0, 64, 0, "farmer", "female"),
            VillagerScheduleKind.STANDARD, "Pearl", 1_000L
        );
        final Fixture fixture = new Fixture(
            directory, database, core, world,
            List.of(world.location(0, 64, 0), world.location(1, 64, 0), world.location(2, 64, 0)),
            List.of(),
            Map.of(unavailable.bedSlotKey(), unavailable),
            List.of(debt)
        );

        final VillagerPopulationCoordinator.PopulationSummary summary = fixture.coordinator.tick(true);

        assertEquals(3, summary.eligibleBeds());
        assertEquals(2, summary.reservedBeds());
        assertEquals(1, summary.missingBeds());
        assertEquals(2, VillageBedOwnerKey.parse(
            core.mannequins.submissions.getFirst().ownerKey()
        ).orElseThrow().bedX());
    }

    private static void registerResident(
        final VillagerCoreApiFixture core,
        final VillagerWorldFixture world,
        final int bedX,
        final String profession
    ) {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), bedX, 64, 0, profession, bedX % 2 == 0 ? "male" : "female"
        );
        core.actors.register(VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(),
            VillagerCoreApiFixture.position(bedX + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
    }

    private static final class Fixture {
        final VillagerResidentRoster roster;
        final VillagerPopulationCoordinator coordinator;

        Fixture(
            final Path directory,
            final VillagerDatabase database,
            final VillagerCoreApiFixture core,
            final VillagerWorldFixture world,
            final List<Location> beds,
            final List<Location> centers,
            final Map<String, VillagerPopulationProvision> pending
        ) throws Exception {
            this(directory, database, core, world, beds, centers, pending, List.of());
        }

        Fixture(
            final Path directory,
            final VillagerDatabase database,
            final VillagerCoreApiFixture core,
            final VillagerWorldFixture world,
            final List<Location> beds,
            final List<Location> centers,
            final Map<String, VillagerPopulationProvision> pending,
            final List<VillagerReplacementDebt> debts
        ) throws Exception {
            this.roster = VillagerResidentRoster.load(database);
            final VillagerReplacementStateView replacements = new VillagerReplacementStateView() {
                @Override
                public List<VillagerReplacementDebt> pendingDebts() {
                    return debts;
                }

                @Override
                public Set<String> reservedIdentityNames() {
                    return Set.of();
                }
            };
            this.coordinator = new VillagerPopulationCoordinator(
                core.actors,
                replacements,
                this.roster,
                new VillagerPopulationProvisionStore(directory.resolve("provisions.yml")),
                new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
                new VillagerPopulationIdentityPolicy(),
                (ignoredWorld, ignoredCenter) -> beds,
                new VillagerPopulationCoordinator.VillageCenters() {
                    @Override public void start() { }
                    @Override public void stop() { }
                    @Override public List<Location> centers() { return centers; }
                },
                id -> id.equals(world.worldId()) ? world.world() : null,
                ignored -> true,
                () -> 5_000L,
                Logger.getLogger("test"),
                pending
            );
        }
    }
}
