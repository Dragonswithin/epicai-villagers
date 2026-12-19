package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.villagers.FakeSurvey;
import ai.epic.villagers.mining.VillagerMountainTripStore;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerWorldReset;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks where a village's miner digs for iron in high ground ({@link VillagerMountainSites}; "High
 * ground, any biome", "Up to 512 blocks", "Tunnel into the side") from Core's ground reads: the nearest ground above
 * y 110 gives a stand on its slope with rock ahead of it, none above y 110 or none read gives no site with its reason,
 * and a stand near an ended tunnel is passed over; the mountain tunnel's cells; and the saved trips, which a reset world
 * loses and a village's earlier key hands to the key it keeps ({@link VillagerMountainTripStore}).
 */
final class VillagerMountainSitesTest {
    private static final UUID WORLD = UUID.fromString("125c0246-0000-4000-8000-000000000002");

    @TempDir
    Path folder;

    @AfterEach
    void forget() {
        VillagerVillageClusterSupport.keyMemory(VillagerVillageClusterSupport.KeyMemory.NONE);
    }

    @Test
    void theNearestHighGroundGivesAStandOnItsSlopeWithRockAhead() {
        // A cliff at x 200 rising from ground at y 100 to y 130, and a farther, higher one at x -300.
        final var site = this.look((x, z) -> fact(x, z, x >= 200 || x <= -300 ? 130 : 100)).site().orElseThrow();
        assertEquals(new VillagerMountainTripStore.Site(199, 101, 0, 0), site);
    }

    @Test
    void groundNoHigherThanY110OrNotReadGivesNoSiteAndSaysWhy() {
        final var flat = this.look((x, z) -> fact(x, z, 108));
        assertTrue(flat.site().isEmpty());
        assertEquals("none of the 3209 columns read within 512 blocks rises above y 110", flat.why());
        final var unread = this.look((x, z) -> new GroundColumnFact(x, z, GroundReadSource.UNREAD, OptionalInt.empty(),
            Optional.empty(), GroundFluid.NONE, OptionalInt.empty(), Optional.empty()));
        assertTrue(unread.site().isEmpty());
        assertTrue(unread.why().contains("none of the ground within 512 blocks has been generated"), unread.why());
        final var sheer = this.look((x, z) -> fact(x, z, x >= 200 ? 130 : 60));
        assertTrue(sheer.site().isEmpty(), "its foot lies below y 96");
        assertTrue(sheer.why().contains("has no slope to tunnel into"), sheer.why());
    }

    @Test
    void aStandNearAnEndedTunnelIsPassedOver() {
        final List<GroundColumnFact> facts = new java.util.ArrayList<>();
        for (int x = 176; x < 240; x++) {
            for (int z = -32; z < 32; z++) {
                facts.add(fact(x, z, x >= 200 ? 130 : 100));
            }
        }
        final var next = VillagerMountainSites.mouth(facts, 0, 0, List.of(new VillagerMountainTripStore.Site(199, 101, 0, 0)))
            .orElseThrow();
        assertEquals(199, next.standX());
        assertTrue(Math.abs(next.standZ()) > VillagerMountainSites.SPENT_CLEARANCE, next.toString());
    }

    @Test
    void theMountainTunnelIsTheBranchTunnelsShapeRunningOnFromTheStand() {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.mountainTunnel(199, 101, 0, 0);
        assertEquals(new VillagerQuarryLayout.Cell(200, 102, 0, VillagerQuarryLayout.Part.BRANCH), cells.get(0));
        assertEquals(new VillagerQuarryLayout.Cell(200, 101, 0, VillagerQuarryLayout.Part.BRANCH), cells.get(1));
        assertEquals(new VillagerQuarryLayout.Cell(204, 102, 0, VillagerQuarryLayout.Part.TORCH), cells.get(10));
        assertEquals(VillagerQuarryLayout.TUNNEL_LENGTH * 2 + 5, cells.size());
        assertEquals(VillagerQuarryLayout.ironTunnel(0, 0, 20, 0, 16).size(), cells.size());
    }

    @Test
    void aResetWorldLosesItsTripsAndAnotherWorldKeepsItsOwn() throws IOException {
        final UUID other = UUID.fromString("125c0246-0000-4000-8000-000000000003");
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final var store = new VillagerMountainTripStore(database);
            store.save(WORLD + ":1:64:1", trip(WORLD));
            store.save(other + ":1:64:1", trip(other));
            VillagerWorldReset.run(database, this.folder, held -> held.contains(WORLD) ? Set.of(WORLD) : Set.of(), Logger.getLogger("test"));
            assertEquals(Set.of(other + ":1:64:1"), store.load().keySet());
            assertEquals(trip(other), store.load().get(other + ":1:64:1"));
        }
    }

    @Test
    void aTripWrittenUnderAnEarlierKeyMovesToTheKeyItKeeps() throws IOException {
        final String first = WORLD + ":-384:67:813";
        final String kept = WORLD + ":-318:69:841";
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            database.write(connection -> {
                for (int[] bed : new int[][] {{-384, 67, 813}, {-375, 64, 773}, {-355, 68, 830}, {-318, 69, 841}, {-340, 70, 860}}) {
                    try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO residents VALUES (?, ?, ?, ?, ?, ?, 'farmer', 'female', 'STANDARD', 'R', 0)")) {
                        statement.setString(1, WORLD + ":" + bed[0] + ":" + bed[1] + ":" + bed[2]);
                        statement.setString(2, UUID.randomUUID().toString());
                        statement.setString(3, WORLD.toString());
                        statement.setInt(4, bed[0]);
                        statement.setInt(5, bed[1]);
                        statement.setInt(6, bed[2]);
                        statement.executeUpdate();
                    }
                }
            });
            new VillagerMountainTripStore(database).save(first, trip(WORLD));
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            VillagerVillageKeyMigration.run(database, Logger.getLogger("test")).orElseThrow();
            assertEquals(Set.of(kept), new VillagerMountainTripStore(database).load().keySet());
        }
    }

    /** A look from the village centre at 0,0 over ground answered by the given columns; Core answers every read at once. */
    private VillagerMountainSites.Result look(final BiFunction<Integer, Integer, GroundColumnFact> ground) {
        final FakeSurvey survey = new FakeSurvey();
        survey.ground = ground;
        final VillagerMountainSites sites = new VillagerMountainSites(survey);
        assertTrue(sites.begin("village", WORLD, 0, 0, List.of()));
        for (int poll = 0; poll < 12; poll++) {
            final Optional<VillagerMountainSites.Result> result = sites.poll();
            if (result.isPresent()) {
                assertTrue(sites.looking().isEmpty());
                return result.orElseThrow();
            }
        }
        throw new AssertionError("the look never finished");
    }

    private static GroundColumnFact fact(final int x, final int z, final int y) {
        return new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(y), Optional.of("minecraft:stone"), GroundFluid.NONE,
            OptionalInt.empty(), Optional.empty());
    }

    private static VillagerMountainTripStore.Trip trip(final UUID world) {
        return new VillagerMountainTripStore.Trip(world, Optional.of(new VillagerMountainTripStore.Site(199, 101, 0, 0)), 3L, 7, false,
            VillagerMountainTripStore.Stage.NIGHT, true, Optional.of(UUID.fromString("125c0246-0000-4000-8000-000000000009")),
            List.of(new VillagerMountainTripStore.Site(150, 120, 30, 2)));
    }
}
