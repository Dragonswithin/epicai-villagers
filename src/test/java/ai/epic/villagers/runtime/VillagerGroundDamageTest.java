package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerGroundDamage} and its store: an explosion's blocks are kept only
 * inside a village's defended area, in its world, where the plan records nothing and an item places
 * them, grass as dirt and each cell once; the cells outlast a restart; a settled cell's row is
 * removed; and a village no capture shows any more loses its cells. Raw survey order remains stable
 * for a running pass while later passes follow the current journal. Real SQLite reopen and failed
 * transactions exercise player precedence and positive mob provenance. A cell's wait after a failure doubles
 * with each one in a row up to four game days, and the count is read back from the table.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerGroundDamageTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Collection<VillagerResidentCapture.Village> villages =
        VillagerResidentViews.capture(1L, this.baker).villages().values();

    @Test
    void keepsWhatAnExplosionEmptiesInsideAVillageAndNothingElse(final VillagerDatabase database) {
        final String key = this.baker.villageKey();
        final VillagerGroundDamage damage = new VillagerGroundDamage(
            new VillagerGroundDamageStore(database), (village, x, y, z) -> x == 12, Logger.getLogger("test"));
        final List<VillagerGroundDamage.Removed> blast = List.of(
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:grass_block[snowy=false]"),
            new VillagerGroundDamage.Removed(11, 62, 0, "minecraft:stone"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:oak_planks"),
            new VillagerGroundDamage.Removed(13, 63, 0, "minecraft:fire[age=1]"),
            new VillagerGroundDamage.Removed(400, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(14, 200, 0, "minecraft:dirt")
        );

        assertEquals(0, damage.exploded(this.villages, UUID.randomUUID(), blast), "another world");
        assertEquals(2, damage.exploded(this.villages, this.world.worldId(), blast));
        assertEquals(0, damage.exploded(this.villages, this.world.worldId(), blast), "each cell once");

        assertEquals(List.of(
            new VillagerGroundDamageStore.Cell(this.world.worldId(), 11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamageStore.Cell(this.world.worldId(), 11, 62, 0, "minecraft:stone")
        ), damage.cells(key), "grass as dirt; the plan's block, the fire, the far cell and the high one left out");

        final VillagerGroundDamage restarted = new VillagerGroundDamage(
            new VillagerGroundDamageStore(database), (village, x, y, z) -> false, Logger.getLogger("test"));
        assertEquals(damage.cells(key), restarted.cells(key), "kept across a restart");

        restarted.settled(key, 11, 63, 0, true);
        restarted.settled(key, 99, 63, 0, false);
        assertEquals(1, new VillagerGroundDamage(new VillagerGroundDamageStore(database), (village, x, y, z) -> false,
            Logger.getLogger("test")).count(key), "a mended cell's row is removed");
    }

    @Test
    void aCellWaitsTwiceAsLongAfterEachFailureInARowUpToFourGameDays(final VillagerDatabase database) throws IOException {
        assertEquals(List.of(6_000L, 12_000L, 24_000L, 48_000L, 96_000L, 96_000L, 96_000L),
            java.util.stream.Stream.of(1, 2, 3, 4, 5, 6, 60).map(VillagerGroundDamage::approachWaitTicks).toList());
        final String key = this.baker.villageKey();
        final var village = this.villages.iterator().next();
        final var store = new VillagerGroundDamageStore(database);
        final var damage = new VillagerGroundDamage(store, (ignored, x, y, z) -> false, Logger.getLogger("test"));
        damage.exploded(this.villages, this.world.worldId(), List.of(new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt")));
        damage.approachFailed(key, damage.claim(key, 11, 63, 0), 1_000L);
        this.world.gameTime(7_000L);
        assertTrue(damage.ageApproachWaits(village), "the first wait ends after 6,000 world ticks");
        assertFalse(damage.approachDeferred(key, 11, 63, 0));
        damage.approachFailed(key, damage.claim(key, 11, 63, 0), 7_000L);
        damage.approachFailed(key, damage.claim(key, 11, 63, 0), 8_000L);
        assertEquals(3, store.load().get(key).getFirst().approachFailures(), "the count is saved beside the tick");
        assertEquals(8_000L, store.load().get(key).getFirst().approachFailedTick());

        final var reopened = new VillagerGroundDamage(store, (ignored, x, y, z) -> false, Logger.getLogger("test"));
        this.world.gameTime(8_000L + 24_000L - 1);
        assertFalse(reopened.ageApproachWaits(village));
        assertTrue(reopened.approachDeferred(key, 11, 63, 0), "three failures in a row wait 24,000 world ticks, across a restart");
        this.world.gameTime(8_000L + 24_000L);
        assertTrue(reopened.ageApproachWaits(village));
        assertFalse(reopened.approachDeferred(key, 11, 63, 0));
        reopened.approachFailed(key, reopened.claim(key, 11, 63, 0), 40_000L);
        assertEquals(4, store.load().get(key).getFirst().approachFailures(), "a wait that ended still counts toward the next");
    }

    @Test
    void aTableSavedBeforeTheFailureCountGainsItAndAnOldMarkCountsAsOneFailure(@TempDir Path folder) throws IOException {
        final Path file = folder.resolve(VillagerDatabase.FILE_NAME);
        final String key = this.baker.villageKey();
        final var village = this.villages.iterator().next();
        try (var db = VillagerDatabase.open(file)) {
            final var ground = new VillagerGroundDamage(new VillagerGroundDamageStore(db), (ignored, x, y, z) -> false, Logger.getLogger("test"));
            ground.exploded(this.villages, this.world.worldId(), List.of(new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt")));
            // The table as a server that ran the earlier build holds it: the tick of a failed approach and no count.
            db.write(connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE mob_ground_damage DROP COLUMN approach_failures");
                    statement.execute("UPDATE mob_ground_damage SET approach_failed_tick=1000");
                }
            });
        }
        try (var db = VillagerDatabase.open(file)) {
            final var store = new VillagerGroundDamageStore(db);
            assertEquals(0, store.load().get(key).getFirst().approachFailures());
            final var ground = new VillagerGroundDamage(store, (ignored, x, y, z) -> false, Logger.getLogger("test"));
            this.world.gameTime(6_999L);
            assertFalse(ground.ageApproachWaits(village));
            assertTrue(ground.approachDeferred(key, 11, 63, 0), "the old mark still makes the cell wait its 6,000 world ticks");
            this.world.gameTime(7_000L);
            assertTrue(ground.ageApproachWaits(village));
            ground.approachFailed(key, ground.claim(key, 11, 63, 0), 7_000L);
            assertEquals(2, store.load().get(key).getFirst().approachFailures(), "and counts as the first failure");
        }
    }

    @Test
    void aTableThatTookOnlyCreeperAndEndermanKeepsItsRowsAndTakesAnyExplosion(@TempDir Path folder) throws IOException {
        // "if someone just blows up a village then they can rebuild it"; SQLite cannot widen a CHECK.
        final Path file = folder.resolve(VillagerDatabase.FILE_NAME);
        final String key = this.baker.villageKey();
        try (var db = VillagerDatabase.open(file)) {
            final var ground = new VillagerGroundDamage(new VillagerGroundDamageStore(db), (ignored, x, y, z) -> false, Logger.getLogger("test"));
            ground.exploded(this.villages, this.world.worldId(), List.of(new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt")));
            // The table as a server that ran the earlier build holds it.
            db.write(connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE mob_ground_damage RENAME TO old_damage");
                    statement.execute("""
                        CREATE TABLE mob_ground_damage (
                            village_key TEXT NOT NULL, world_id TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
                            original_block_data TEXT NOT NULL, cause TEXT NOT NULL CHECK(cause IN ('CREEPER','ENDERMAN')),
                            approach_failed_tick INTEGER NOT NULL DEFAULT -1,
                            approach_failures INTEGER NOT NULL DEFAULT 0,
                            PRIMARY KEY (village_key, x, y, z))""");
                    statement.execute("INSERT INTO mob_ground_damage SELECT * FROM old_damage");
                    statement.execute("DROP TABLE old_damage");
                }
            });
        }
        try (var db = VillagerDatabase.open(file)) {
            final var store = new VillagerGroundDamageStore(db);
            assertEquals(1, store.load().get(key).size(), "the creeper's cell is kept");
            final var ground = new VillagerGroundDamage(store, (ignored, x, y, z) -> false, Logger.getLogger("test"));
            assertEquals(1, ground.mobRemoved(this.villages, this.world.worldId(),
                List.of(new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt")), VillagerGroundDamageStore.Cause.EXPLOSION));
            assertEquals(2, store.load().get(key).size());
        }
        try (var db = VillagerDatabase.open(file)) {
            assertEquals(2, new VillagerGroundDamageStore(db).load().get(key).size(), "a second start leaves the table as it is");
        }
    }

    @Test
    void reusesRawSurveyOrderUntilTheOriginalJournalReallyChanges(final VillagerDatabase database) {
        final String village = this.baker.villageKey();
        final var store = new VillagerGroundDamageStore(database);
        final var damage = new VillagerGroundDamage(store, (key, x, y, z) -> false, Logger.getLogger("test"));
        final var firstBlock = new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt");
        final var secondBlock = new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:stone");
        damage.exploded(villages, world.worldId(), List.of(firstBlock));
        final var first = damage.surveyOrder(village);
        damage.exploded(villages, world.worldId(), List.of(firstBlock));
        damage.withdraw(village, 9, 62, 0);
        assertSame(first, damage.surveyOrder(village));
        damage.exploded(villages, world.worldId(), List.of(secondBlock));
        assertEquals(1, first.size());
        assertEquals(List.of(10, 11), damage.surveyOrder(village).stream().map(VillagerGroundDamageStore.Cell::x).toList());
        final var reopened = new VillagerGroundDamage(store, (key, x, y, z) -> false, Logger.getLogger("test"));
        assertEquals(damage.surveyOrder(village), reopened.surveyOrder(village));
        reopened.seen(Set.of(), 1);
        reopened.seen(Set.of(), 1 + VillagerGroundDamage.ABSENT_TICKS);
        assertTrue(reopened.surveyOrder(village).isEmpty());
        assertEquals(1, reopened.exploded(villages, world.worldId(), List.of(firstBlock)));
    }

    @Test
    void realPlayerEditVetoesBothMobCausesAcrossVillagesAndRestart(@TempDir Path folder) throws IOException {
        final Path file = folder.resolve(VillagerDatabase.FILE_NAME);
        final UUID id = world.worldId();
        final String village = baker.villageKey();
        final var original = new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt");
        final var other = new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:stone");
        final var ignoredPit = new VillagerGroundDamage.Removed(13, 63, 0, "minecraft:dirt");
        final var cell = new VillagerGroundDamageStore.Cell(id, 11, 63, 0, "minecraft:dirt");
        try (var db = VillagerDatabase.open(file)) {
            final var store = new VillagerGroundDamageStore(db);
            // Old pit/mixed-blast work is retained for history; it grants no current placement.
            db.write(connection -> {
                try (var insert = connection.prepareStatement(
                        "INSERT INTO ground_damage VALUES (?,?,14,63,0,'minecraft:dirt')")) {
                    insert.setString(1, village);
                    insert.setString(2, id.toString());
                    insert.executeUpdate();
                }
            });
            final var ground = new VillagerGroundDamage(store, (v,x,y,z) -> false, Logger.getLogger("test"));
            assertTrue(ground.repairVillages().isEmpty());
            assertFalse(ground.kept(village, 14, 63, 0));
            assertFalse(ground.repairInterest(id, 14, 63, 0));
            assertFalse(ground.playerProtected(id, 14, 63, 0));
            assertEquals(0, ground.keep(village, List.of(cell)));
            ground.ignoring((v, x, y, z) -> x == ignoredPit.x());
            assertEquals(1, ground.mobRemoved(villages, id, List.of(original, ignoredPit), VillagerGroundDamageStore.Cause.CREEPER));
            assertEquals(1, ground.mobRemoved(villages, id, List.of(other), VillagerGroundDamageStore.Cause.ENDERMAN));
            assertEquals(Set.of(village), ground.repairVillages());
            assertTrue(ground.repairInterest(id, 11, 63, 0));
            assertFalse(ground.playerProtected(id, 11, 63, 0));
            final var originalOrder = ground.journal(village);
            // An overlapping village's original is also revoked by this physical player edit.
            assertEquals(List.of(cell), store.add("second-village", List.of(cell), VillagerGroundDamageStore.Cause.ENDERMAN));
            assertTrue(ground.playerEdited(id, 11, 63, 0));
            assertFalse(ground.current(village, originalOrder));
            assertFalse(ground.kept(village, 11, 63, 0));
            assertTrue(ground.kept(village, 12, 63, 0));
            assertFalse(ground.playerProtected(UUID.randomUUID(), 11, 63, 0));
            assertTrue(ground.playerEdited(id, 11, 63, 0));
            assertTrue(store.add("second-village", List.of(cell), VillagerGroundDamageStore.Cause.CREEPER).isEmpty());
        }
        try (var db = VillagerDatabase.open(file)) {
            final var store = new VillagerGroundDamageStore(db);
            final var ground = new VillagerGroundDamage(store, (v,x,y,z) -> false, Logger.getLogger("test"));
            assertTrue(ground.playerProtected(id, 11, 63, 0));
            assertFalse(ground.kept("second-village", 11, 63, 0));
            assertFalse(ground.kept(village, 14, 63, 0));
            assertTrue(ground.kept(village, 12, 63, 0));
            for (var cause : VillagerGroundDamageStore.Cause.values()) {
                assertEquals(0, ground.mobRemoved(villages, id, List.of(original), cause));
            }
            assertEquals(0, ground.keep(village, List.of(cell)));
            db.read(connection -> {
                try (var stmt = connection.createStatement()) {
                    try (var row = stmt.executeQuery("SELECT block_data FROM ground_damage")) {
                        assertTrue(row.next());
                        assertEquals("minecraft:dirt", row.getString(1));
                    }
                    try (var row = stmt.executeQuery("SELECT count(*),min(cause) FROM mob_ground_damage")) {
                        assertTrue(row.next());
                        assertEquals(1, row.getInt(1));
                        assertEquals("ENDERMAN", row.getString(2));
                    }
                }
                return null;
            });
        }
    }

    @Test
    void unreadableOrUncommittedPlayerEditsVetoBeforeAnyNewRepair(VillagerDatabase db) throws IOException {
        final UUID id = world.worldId();
        final var store = new VillagerGroundDamageStore(db);
        final var ground = new VillagerGroundDamage(store, (v,x,y,z) -> false, Logger.getLogger("test"));
        final var hit = new VillagerGroundDamage.Removed(11,63,0,"minecraft:dirt");
        assertEquals(1, ground.exploded(villages, id, List.of(hit)));
        db.write(connection -> {
            try (var stmt = connection.createStatement()) {
                stmt.execute("ALTER TABLE player_ground_edits RENAME TO hidden_player_edits");
            }
        });
        assertFalse(ground.playerEdited(id,11,63,0));
        assertTrue(ground.playerProtected(id,11,63,0));
        assertFalse(ground.kept(baker.villageKey(),11,63,0));
        final var unreadable = new VillagerGroundDamage(store, (v,x,y,z) -> false, Logger.getLogger("test"));
        assertTrue(unreadable.playerProtected(id,12,63,0));
        assertTrue(unreadable.repairVillages().isEmpty());
        assertEquals(0, unreadable.exploded(villages,id,List.of(hit)));
        db.write(connection -> {
            try (var stmt = connection.createStatement()) {
                stmt.execute("ALTER TABLE hidden_player_edits RENAME TO player_ground_edits");
            }
        });
        assertTrue(ground.repairInterest(id,11,63,0));
        assertTrue(ground.playerEdited(id,11,63,0));
        assertEquals(Set.of(new VillagerGroundDamageStore.Position(id,11,63,0)), store.playerEdits());
        assertTrue(store.load().isEmpty());
    }

    @Test
    void aVillageNoCaptureShowsAnyMoreLosesItsCells(final VillagerDatabase database) {
        final String key = this.baker.villageKey();
        final VillagerGroundDamage damage = new VillagerGroundDamage(
            new VillagerGroundDamageStore(database), (village, x, y, z) -> false, Logger.getLogger("test"));
        damage.exploded(this.villages, this.world.worldId(), List.of(new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt")));

        damage.seen(Set.of(), 100L);
        damage.seen(Set.of(key), 200L);
        damage.seen(Set.of(), 300L);
        damage.seen(Set.of(), 299L + VillagerGroundDamage.ABSENT_TICKS);
        assertEquals(1, damage.count(key), "seen again in between, so the count began anew");
        damage.seen(Set.of(), 300L + VillagerGroundDamage.ABSENT_TICKS);
        assertTrue(damage.villages().isEmpty());
        assertEquals(0, new VillagerGroundDamage(new VillagerGroundDamageStore(database), (village, x, y, z) -> false,
            Logger.getLogger("test")).count(key));
    }

    @Test
    void groundFarBelowTheLowestHomeIsNotTheVillagesToMend(final VillagerDatabase database) {
        // Live 2026-11-23 on the test server: a creeper blast 23 blocks below Stonefield's homes, in a ravine wall, sent
        // builders onto ledges with no way up.
        final String key = this.baker.villageKey();
        final int home = this.villages.iterator().next().homesteads().getFirst().bedY();
        final VillagerGroundDamageStore store = new VillagerGroundDamageStore(database);
        final VillagerGroundDamage first = new VillagerGroundDamage(store, (village, x, y, z) -> false, Logger.getLogger("test"));
        assertEquals(1, first.exploded(this.villages, this.world.worldId(), List.of(
            new VillagerGroundDamage.Removed(11, home - VillagerGroundDamage.MAX_DEPTH_BELOW_HOMES, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, home - VillagerGroundDamage.MAX_DEPTH_BELOW_HOMES - 1, 0, "minecraft:dirt"))));
        // A cell kept before the rule is restored at start and withdrawn on the next pass.
        assertDoesNotThrow(() -> store.add(key, List.of(new VillagerGroundDamageStore.Cell(this.world.worldId(), 12, home - 20, 0,
            "minecraft:stone")), VillagerGroundDamageStore.Cause.CREEPER));
        final VillagerGroundDamage damage = new VillagerGroundDamage(store, (village, x, y, z) -> false, Logger.getLogger("test"));
        assertEquals(2, damage.cells(key).size());
        assertEquals(1, damage.retireDeep(this.villages));
        assertEquals(1, damage.cells(key).size());
        assertEquals(home - VillagerGroundDamage.MAX_DEPTH_BELOW_HOMES, damage.cells(key).getFirst().y());
    }
}
