package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.FakeWorldActions;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerUnattendedGrowth}: awake time is owed to each field cell and planted sapling and turned
 * into random ticks at vanilla's rate for Core to apply; nothing is owed while the villages rest; a cell Core had no
 * allowance for keeps its span for the next pass, and one already ticking, or a cell that took its ticks, spends it; a sapling
 * that grew is forgotten; what is owed and planted outlasts a restart; and the switch credits nothing.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerUnattendedGrowthTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.farmer);
    private final FakeWorldActions actions = new ai.epic.villagers.VillagerCoreApiFixture().worldActions;
    private final VillagerUnattendedGrowth.Cell wheat = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 3, 65, 3);
    private final VillagerUnattendedGrowth.Cell carrots = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 4, 65, 3);
    /** The means asked of the draw, which returns its mean rounded so the test can follow it. */
    private final List<Double> means = new ArrayList<>();

    private VillagerUnattendedGrowth growth(final VillagerGrowthStore store, final boolean enabled) {
        return new VillagerUnattendedGrowth(this.actions, village -> List.of(this.wheat, this.carrots), village -> List.of(), (cell, foresterSeed) -> true,
            worldId -> Optional.of(3), mean -> {
                this.means.add(mean);
                return (int) Math.round(mean);
            }, store, Logger.getLogger("test"), enabled);
    }

    @Test
    void cultivatedBushUsesOneTypedTickBudgetAcrossLoadingAndRest() {
        final var berry = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 50, 70, -8);
        final var rows = new ArrayList<>(List.of(berry, berry));
        final var growth = new VillagerUnattendedGrowth(this.actions, village -> List.of(this.wheat),
            village -> List.copyOf(rows), (cell, foresterSeed) -> true, world -> Optional.of(3), mean -> (int) Math.round(mean),
            VillagerGrowthStore.none(), Logger.getLogger("test"), true);
        growth.tick(0, this.capture, false);
        growth.tick(50_000, this.capture, true);
        assertTrue(this.actions.randomTicks.isEmpty());
        this.actions.randomTickRefusal = cell -> cell.x() == berry.x() ? Optional.of("budget_exhausted") : Optional.empty();
        growth.tick(54_096, this.capture, false);
        assertEquals(Map.of(berry, 4_096L), growth.owed());
        this.actions.randomTickRefusal = cell -> Optional.of("chunk_loading");
        growth.tick(58_192, this.capture, false);
        final var call = this.actions.randomTicks.getLast();
        assertEquals(this.world.worldId(), call.worldId());
        assertEquals(2, call.cells().size());
        final var bush = call.cells().stream().filter(cell -> cell.x() == berry.x()).findFirst().orElseThrow();
        assertEquals(Optional.of("minecraft:sweet_berry_bush"), bush.expectedBlockKey());
        assertEquals(70, bush.y());
        assertEquals(-8, bush.z());
        assertEquals(6, bush.ticks());
        assertTrue(call.cells().stream().filter(cell -> cell.x() != berry.x()).allMatch(cell -> cell.expectedBlockKey().isEmpty()));
        assertTrue(growth.owed().isEmpty(), "Core owns queued application and repeats the exact material check at arrival");
        rows.clear();
        growth.tick(62_288, this.capture, false);
        assertEquals(1, this.actions.randomTicks.getLast().cells().size(), "previous row membership confers no continuing authority");
        rows.add(berry);
        growth.tick(62_288 + 2 * VillagerUnattendedGrowth.MAX_OWED_TICKS, this.capture, false);
        assertEquals(Math.round(VillagerUnattendedGrowth.MAX_OWED_TICKS * 3.0 / 4096),
            this.actions.randomTicks.getLast().cells().stream().filter(cell -> cell.x() == berry.x()).findFirst().orElseThrow().ticks());
    }

    @Test
    void awakeTimeBecomesRandomTicksAtVanillasRateAndRestingCreditsNothing() {
        final VillagerUnattendedGrowth growth = this.growth(VillagerGrowthStore.none(), true);
        growth.tick(0L, this.capture, false);
        assertTrue(this.actions.randomTicks.isEmpty(), "the first pass only sets the clock");
        growth.tick(4_096L, this.capture, false);
        assertEquals(1, this.actions.randomTicks.size());
        assertEquals(List.of(3, 3), this.actions.randomTicks.getLast().cells().stream().map(cell -> cell.ticks()).toList(),
            "4,096 ticks at randomTickSpeed 3 is 3 random ticks a block on average");
        assertEquals(VillagerUnattendedGrowth.PURPOSE, this.actions.randomTicks.getLast().purposeCode());
        assertTrue(growth.owed().isEmpty(), "applied: spent");

        // The villages rest with nobody online: no time is owed, and the clock starts again at the wake.
        growth.tick(4_096L + 10_000L, this.capture, true);
        growth.tick(4_096L + 10_000L + 4_096L, this.capture, false);
        assertEquals(2, this.actions.randomTicks.size());
        assertEquals(3, this.actions.randomTicks.getLast().cells().getFirst().ticks(), "the rest was not credited");
    }

    @Test
    void eachVillageTalliesCoresAnswersOnceAMinute() {
        final List<String> lines = new ArrayList<>();
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord entry) {
                lines.add(entry.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerUnattendedGrowth growth = new VillagerUnattendedGrowth(this.actions, village -> List.of(this.wheat, this.carrots), village -> List.of(), (cell, foresterSeed) -> true,
            worldId -> Optional.of(3), mean -> (int) Math.round(mean), VillagerGrowthStore.none(), logger, true);
        this.actions.randomTickRefusal = cell -> cell.x() == 3 ? Optional.empty() : Optional.of("chunk_loading");
        growth.tick(0L, this.capture, false);
        growth.tick(4_096L, this.capture, false);
        assertTrue(lines.stream().noneMatch(line -> line.startsWith("unattended_growth")), "a minute has not passed");
        this.actions.randomTickRefusal = cell -> Optional.of("already_ticking");
        growth.tick(8_192L, this.capture, false);
        assertEquals(List.of("unattended_growth village=village-a asked=4 given=1 ticks=3 already_ticking=2 chunk_loading=1"
            + " budget_exhausted=0 other=0"), lines.stream().filter(line -> line.startsWith("unattended_growth")).toList());
    }

    @Test
    void aSpentAllowanceKeepsTheSpanAndATickingChunkSpendsIt() {
        final VillagerUnattendedGrowth growth = this.growth(VillagerGrowthStore.none(), true);
        this.actions.randomTickRefusal = cell -> cell.x() == 3 ? Optional.of("budget_exhausted") : Optional.of("already_ticking");
        growth.tick(0L, this.capture, false);
        growth.tick(4_096L, this.capture, false);
        assertEquals(Map.of(this.wheat, 4_096L), growth.owed(), "Paper grew the carrots' chunk; the wheat's waits for Core's allowance");
        this.actions.randomTickRefusal = cell -> Optional.empty();
        growth.tick(8_192L, this.capture, false);
        assertEquals(6, this.actions.randomTicks.getLast().cells().stream().filter(cell -> cell.x() == 3).findFirst().orElseThrow().ticks(),
            "both spans, drawn together");
        assertTrue(growth.owed().isEmpty());
    }

    @Test
    void aFieldGrowsByItsFarmlandAndItsCrop() {
        // villagers-review, 2026-11-15 (12): only the crop was ticked, so rain-wet farmland never dried.
        final VillagerFarmCell cell = new VillagerFarmCell(this.world.worldId(), 3, 63, 0);
        assertEquals(List.of(new VillagerUnattendedGrowth.Cell(this.world.worldId(), 3, 63, 0),
            new VillagerUnattendedGrowth.Cell(this.world.worldId(), 3, 64, 0)), VillagerUnattendedGrowth.fieldCells(List.of(cell)));
    }

    @Test
    void ticksGivenBeforeTheAllowanceRanOutAreNotOwedAgain() {
        // villagers-review, 2026-11-15: a cell given part of its ticks before budget_exhausted kept its whole span.
        final VillagerUnattendedGrowth growth = this.growth(VillagerGrowthStore.none(), true);
        this.actions.randomTickRefusal = cell -> cell.x() == 3 ? Optional.of("budget_exhausted") : Optional.of("already_ticking");
        growth.tick(0L, this.capture, false);
        this.actions.randomTicksBeforeRefusal = cell -> cell.ticks() / 3;
        growth.tick(4_096L, this.capture, false);
        final int asked = this.actions.randomTicks.getLast().cells().stream().filter(cell -> cell.x() == 3).findFirst().orElseThrow().ticks();
        assertEquals(4_096L * (asked - asked / 3) / asked, growth.owed().get(this.wheat), "only the share not given stays owed");
    }

    @Test
    void aPlantedSaplingGrowsUntilItIsATreeAndWhatIsOwedOutlastsARestart(final VillagerDatabase database) {
        final VillagerGrowthStore store = new VillagerGrowthStore(database);
        final VillagerUnattendedGrowth growth = this.growth(store, true);
        final VillagerUnattendedGrowth.Cell sapling = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 20, 64, 5);
        final var original = this.receipt(sapling, "minecraft:oak_sapling", 100);
        assertTrue(growth.planted(this.farmer.villageKey(), original));
        this.actions.randomTickRefusal = cell -> cell.x() == 20 ? Optional.empty() : Optional.of("budget_exhausted");
        growth.tick(0L, this.capture, false);
        growth.tick(4_096L, this.capture, false);
        assertTrue(this.actions.randomTicks.getLast().cells().stream().anyMatch(cell -> cell.x() == 20), "the sapling is asked too");
        growth.stop();

        final VillagerUnattendedGrowth again = this.growth(store, true);
        assertEquals(original.afterBlockKey(), again.saplings().get(sapling).block());
        assertEquals(Map.of(this.wheat, 4_096L, this.carrots, 4_096L), again.owed(), "the budget's unspent spans, kept");

        this.actions.randomTickRefusal = cell -> cell.x() == 20 ? Optional.of("not_randomly_ticked") : Optional.empty();
        again.tick(10L, this.capture, false);
        again.tick(10L + 4_096L, this.capture, false);
        assertTrue(again.saplings().isEmpty(), "a tree takes no random ticks: the sapling grew and is forgotten");
        assertTrue(this.growth(store, true).saplings().isEmpty());
    }

    @Test
    void distinctNativeReplacementRetiresTheOriginalOnceAndALaterPlantUsesItsOwnSpecies(final VillagerDatabase database) {
        final var store = new VillagerGrowthStore(database);
        final var cell = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 20, 64, 5);
        final var oak = this.receipt(cell, "minecraft:oak_sapling", 100);
        final var birch = this.receipt(cell, "minecraft:birch_sapling", 200);
        final var first = this.growth(store, true);
        assertTrue(first.planted(this.farmer.villageKey(), oak));
        final String unrelated = "minecraft:wheat";
        this.actions.randomTickRefusal = request -> request.x() == cell.x()
            && request.expectedBlockKey().stream().anyMatch(key -> !key.equals(unrelated))
            ? Optional.of("block_changed") : Optional.empty();
        first.tick(0, this.capture, false);
        first.tick(4096, this.capture, false);
        assertTrue(first.saplings().isEmpty(), "the replacement wheat cannot receive the oak's ticks");
        final var next = this.growth(store, true);
        assertTrue(next.planted(this.farmer.villageKey(), oak));
        assertTrue(next.saplings().isEmpty(), "replaying the old confirmed forestry step cannot rearm a retired planting");
        assertTrue(next.planted(this.farmer.villageKey(), birch));
        assertTrue(next.planted(this.farmer.villageKey(), this.receipt(cell, "minecraft:spruce_sapling", 50)));
        this.actions.randomTickRefusal = request -> Optional.of("chunk_loading");
        next.tick(100, this.capture, false);
        next.tick(4196, this.capture, false);
        final var queued = this.actions.randomTicks.getLast().cells().stream().filter(request -> request.x() == cell.x()).findFirst().orElseThrow();
        assertEquals(Optional.of(birch.afterBlockKey()), queued.expectedBlockKey());
        assertTrue(next.owed().isEmpty(), "generated chunk work stays on Core's usual deferred queue");
        assertEquals(birch.requestId().value(), this.growth(store, true).saplings().get(cell).request());
    }

    @Test
    void aPlayerSaplingAtTheSameRecordedCellExcludesSupplementalTicksAfterRestart(final VillagerDatabase database) {
        final var cell = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 20, 64, 5);
        final var store = new VillagerGrowthStore(database);
        final var original = this.receipt(cell, "minecraft:oak_sapling", 100);
        assertTrue(this.growth(store, true).planted(this.farmer.villageKey(), original));
        new VillagerPlayerSaplings(database, Logger.getLogger("test")).record(cell.worldId(), cell.x(), cell.y(), cell.z());
        final var players = new VillagerPlayerSaplings(database, Logger.getLogger("test"));
        final var growth = new VillagerUnattendedGrowth(this.actions, v -> List.of(cell), v -> List.of(),
            players::mayGrow, world -> Optional.of(3), mean -> 3, store, Logger.getLogger("test"), true);
        growth.tick(0, this.capture, false);
        growth.tick(4096, this.capture, false);
        assertTrue(this.actions.randomTicks.isEmpty(), "even an overlapping field cannot borrow this player sapling");
    }

    @Test
    void acceptedPlayerSeedEditsCancelTheOriginalQueuedCoordinatesAndRetireThePlanting(final VillagerDatabase database) {
        final var store = new VillagerGrowthStore(database);
        final var originalCell = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 20, 64, 5);
        final var adjacent = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 21, 64, 5);
        final var old = this.receipt(originalCell, "minecraft:oak_sapling", 100);
        final var growth = this.growth(store, true);
        assertTrue(growth.planted(this.farmer.villageKey(), old));
        assertTrue(growth.planted(this.farmer.villageKey(), this.receipt(adjacent, "minecraft:oak_sapling", 200)));
        this.actions.randomTickRefusal = request -> Optional.of("chunk_loading");
        growth.tick(0, this.capture, false);
        growth.tick(4_096, this.capture, false);
        final var monitor = new VillagerPlayerSaplings(database, Logger.getLogger("test"));
        monitor.onSeedEdit(growth::playerEditedSeed);
        this.world.set(20, 64, 5, org.bukkit.Material.OAK_SAPLING);
        final var edited = this.world.world().getBlockAt(20, 64, 5);
        final var player = ai.epic.villagers.VillagerWorldFixture.nativeEntity(org.bukkit.entity.Player.class,
            java.util.UUID.randomUUID(), org.bukkit.entity.EntityType.PLAYER);
        monitor.onPlace(new org.bukkit.event.block.BlockPlaceEvent(edited, null, edited, null, player, false, null));
        assertTrue(this.actions.tickCancellations.isEmpty(), "a disallowed placement cannot revoke the old seed");
        assertTrue(monitor.mayGrow(originalCell, true));
        monitor.onBreak(new org.bukkit.event.block.BlockBreakEvent(edited, player));
        final var scope = new FakeWorldActions.TickCancellation(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,
            VillagerUnattendedGrowth.PURPOSE, this.world.worldId(), new ai.epic.core.api.world.BlockCoordinate(20, 64, 5));
        assertEquals(List.of(scope), this.actions.tickCancellations);
        monitor.onPlace(new org.bukkit.event.block.BlockPlaceEvent(edited, null, edited, null, player, true, null));
        assertEquals(List.of(scope, scope), this.actions.tickCancellations);
        org.junit.jupiter.api.Assertions.assertFalse(monitor.mayGrow(originalCell, true));
        assertTrue(growth.planted(this.farmer.villageKey(), old), "cold forestry can replay the same original");
        assertEquals(java.util.Set.of(adjacent), this.growth(store, true).saplings().keySet());
        final var overlappingField = new VillagerUnattendedGrowth(this.actions, v -> List.of(originalCell), v -> List.of(),
            monitor::mayGrow, world -> Optional.of(3), mean -> 3, store, Logger.getLogger("test"), true);
        overlappingField.tick(0, this.capture, false);
        overlappingField.tick(4096, this.capture, false);
        assertTrue(this.actions.randomTicks.getLast().cells().stream().allMatch(cell -> cell.x() == adjacent.x()));
        this.world.set(30, 64, 5, org.bukkit.Material.STONE);
        monitor.onBreak(new org.bukkit.event.block.BlockBreakEvent(this.world.world().getBlockAt(30, 64, 5), player));
        assertEquals(2, this.actions.tickCancellations.size(), "ordinary mining does not call Core growth cancellation");
    }

    @Test
    void aDeferredRetirementCannotCancelOrRemoveAFreshOriginalAtTheSameCell(final VillagerDatabase database) throws Exception {
        final var store = new VillagerGrowthStore(database);
        final var cell = new VillagerUnattendedGrowth.Cell(this.world.worldId(), 20, 64, 5);
        final var original = this.receipt(cell, "minecraft:oak_sapling", 100);
        final var later = this.receipt(cell, "minecraft:oak_sapling", 200);
        final var growth = this.growth(store, true);
        assertTrue(growth.planted(this.farmer.villageKey(), original));
        database.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER refuse_retirement BEFORE UPDATE OF active ON sapling_growth_sources "
                    + "BEGIN SELECT RAISE(ABORT,'retirement unavailable'); END");
            }
        });
        growth.playerEditedSeed(cell);
        assertTrue(growth.saplings().isEmpty(), "stop submitting the original immediately");
        assertEquals(1, this.actions.tickCancellations.size());
        database.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER refuse_retirement");
            }
        });
        assertTrue(growth.planted(this.farmer.villageKey(), later));
        growth.tick(0, this.capture, false);
        growth.tick(4096, this.capture, false);
        assertEquals(1, this.actions.tickCancellations.size(), "only the metadata write may be retried");
        assertEquals(later.requestId().value(), this.growth(store, true).saplings().get(cell).request());
    }

    private ai.epic.core.api.world.WorldActionReceipt receipt(VillagerUnattendedGrowth.Cell cell, String block, long second) {
        final var actor = this.farmer.actorId();
        final var at = new ai.epic.core.api.WorldPosition(cell.worldId(), "minecraft:overworld", cell.x()+0.5, cell.y(), cell.z()+0.5, 0, 0);
        return new ai.epic.core.api.world.WorldActionReceipt(new ai.epic.core.api.world.WorldActionRequestId(java.util.UUID.randomUUID()),
            actor, ai.epic.core.api.world.WorldActionKind.PLACE_BLOCK, at, "minecraft:air", block,
            Map.of(new ai.epic.core.api.inventory.ItemKey(block), -1), actor.value().toString(), java.time.Instant.ofEpochSecond(second));
    }

    @Test
    void switchedOffItCreditsNothing() {
        final VillagerUnattendedGrowth growth = this.growth(VillagerGrowthStore.none(), false);
        growth.tick(0L, this.capture, false);
        growth.tick(40_000L, this.capture, false);
        assertTrue(this.actions.randomTicks.isEmpty());
        assertTrue(this.means.isEmpty());
    }
}
