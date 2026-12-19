package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the quarry's iron branch ("Miners seek ore") through {@link VillagerQuarryProgress} on a
 * saved quarry whose short stair is dug to its bottom at y 16: a village that wants iron digs a straight two-high
 * tunnel on from the bottom step with a stone pickaxe and not with a wooden one, the ordinary vein rule takes ore beside
 * the tunnel but leaves the tunnel's own cells to it, the branch pauses, resumes and ends with one line each, its
 * cursor survives a new progress over the same database, water, a cave or an open floor ends it, and
 * {@link VillagerIronWant} reads an unmet iron need against the chests. The ground is a block map in solid stone.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerQuarryIronBranchTest {
    private static final String VILLAGE = "village";
    /** A quarry at 0,0 whose ground is at y 20: its stair has two steps, the bottom one's feet at y 16. */
    private static final VillagerQuarryStore.Quarry SITE = new VillagerQuarryStore.Quarry(0, 0, 20, 0, 16, 0, false);
    private static final int STONE = 2;
    private static final int WOOD = 1;

    private final Map<String, String> blocks = new HashMap<>();
    private final List<String> lines = new ArrayList<>();
    private final VillagerWorldFixture clock = new VillagerWorldFixture();
    private final World world = this.clock.world();
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World w, final int x, final int z) {
            return Optional.of(20);
        }

        @Override
        public Optional<String> key(final World w, final int x, final int y, final int z) {
            return Optional.of(VillagerQuarryIronBranchTest.this.blocks.getOrDefault(x + "," + y + "," + z,
                y <= 20 ? "minecraft:stone" : "minecraft:air"));
        }
    };
    private final Logger logger = Logger.getAnonymousLogger();

    {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerQuarryIronBranchTest.this.lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    @Test
    void aVillageThatWantsNoIronEndsItsStairAtTheBottomAsBefore(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        assertEquals(new VillagerQuarryProgress.Wait("a new stair begins"), work.next(VILLAGE, this.world, STONE, false, false, () -> false));
        assertTrue(new VillagerQuarryStore(db).branches().load().isEmpty());
    }

    @Test
    void aWoodenPickaxeBeginsTheBranchButDigsNothingAndAMomentWithoutWantKeepsTheStair(final VillagerDatabase db) throws Exception {
        // Live 2026-11-30, the test server, Firholt: the miner waited with a wooden pickaxe, one read found no want, and the stair
        // ended at its bottom with no branch.
        final var work = this.dugToBottom(db);
        final var wait = assertInstanceOf(VillagerQuarryProgress.Wait.class, work.next(VILLAGE, this.world, WOOD, false, false, () -> true));
        assertEquals(VillagerIronBranch.PICKAXE_WAIT, wait.reason());
        assertEquals(1, new VillagerQuarryStore(db).branches().load().size(), "begun, so it can pause");

        assertInstanceOf(VillagerQuarryProgress.Wait.class, work.next(VILLAGE, this.world, WOOD, false, false, () -> false));
        assertFalse(new VillagerQuarryStore(db).load().get(VILLAGE).stairEnded(), "paused, the stair held");
        assertEquals(VillagerIronBranch.PICKAXE_WAIT, assertInstanceOf(VillagerQuarryProgress.Wait.class,
            work.next(VILLAGE, this.world, WOOD, false, false, () -> true)).reason());
        assertInstanceOf(VillagerQuarryProgress.Dig.class, work.next(VILLAGE, this.world, STONE, false, false, () -> true));
    }

    @Test
    void aStonePickaxeDigsTheTunnelHeadThenFeetAndARestartKeepsItsPlace(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        assertEquals(this.tunnel(1, 17), this.dig(work));
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("begins an iron branch leading E from its stair's bottom at 3,16,0")),
            this.lines.toString());
        this.cut(work, this.tunnel(1, 17));
        assertEquals(this.tunnel(1, 16), this.dig(work));
        this.cut(work, this.tunnel(1, 16));
        final var reopened = new VillagerQuarryProgress(new VillagerQuarryStore(db), this.ground, this.logger);
        assertEquals(this.tunnel(2, 17), this.dig(reopened));
        assertEquals(2, new VillagerQuarryStore(db).branches().load().get(VILLAGE).next());
        assertFalse(new VillagerQuarryStore(db).load().get(VILLAGE).stairEnded());
    }

    @Test
    void ironOreBesideTheTunnelIsFollowedAndOreInItsPathIsLeftToTheTunnel(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        this.dig(work);
        this.blocks.put("4,17,1", "minecraft:iron_ore");
        this.blocks.put("5,17,0", "minecraft:iron_ore");
        this.cut(work, this.tunnel(1, 17));
        assertEquals(new VillagerQuarryLayout.Cell(4, 17, 1, VillagerQuarryLayout.Part.BRANCH),
            assertInstanceOf(VillagerQuarryProgress.Dig.class, work.next(VILLAGE, this.world, STONE, false, false, () -> true)).cell());
        assertEquals(List.of(new VillagerQuarryLayout.Cell(4, 17, 1, VillagerQuarryLayout.Part.BRANCH)),
            new VillagerQuarryStore(db).loadOres().get(VILLAGE));
        // The ore beside the tunnel is walked to down the stair to its bottom step, never to a step past it.
        assertEquals(Optional.of(VillagerQuarryLayout.tunnelEntry(0, 0, 20, 0, 16)),
            work.branchEntry(VILLAGE, new VillagerQuarryLayout.Cell(4, 17, 1, VillagerQuarryLayout.Part.BRANCH)));
        assertTrue(work.nearBranch(VILLAGE, 30, 16, 0));
        assertFalse(work.nearBranch(VILLAGE, 30, 40, 0));
        assertEquals(Optional.empty(), work.branchEntry(VILLAGE, new VillagerQuarryLayout.Cell(0, 20, 0, VillagerQuarryLayout.Part.PIT)));
    }

    @Test
    void theBranchPausesResumesAndEndsAfterThreeDaysWithoutWant(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        this.clock.gameTime(24_000L);
        this.dig(work);
        final var paused = assertInstanceOf(VillagerQuarryProgress.Wait.class, work.next(VILLAGE, this.world, STONE, false, false, () -> false));
        assertTrue(paused.reason().contains("paused"), paused.reason());
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("pauses its iron branch")), this.lines.toString());
        assertFalse(new VillagerQuarryStore(db).load().get(VILLAGE).stairEnded());
        assertEquals(this.tunnel(1, 17), this.dig(work));
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("resumes its iron branch")), this.lines.toString());
        work.next(VILLAGE, this.world, STONE, false, false, () -> false);
        this.clock.gameTime(24_000L * 4);
        assertEquals(new VillagerQuarryProgress.Wait("a new stair begins"), work.next(VILLAGE, this.world, STONE, false, false, () -> false));
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("iron branch ends at cut 0: the village has not wanted iron for 3 days")),
            this.lines.toString());
        assertTrue(new VillagerQuarryStore(db).branches().load().get(VILLAGE).ended());
    }

    @Test
    void waterBesideTheNextCellEndsTheBranchAndTheStair(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        this.blocks.put("4,18,0", "minecraft:water");
        assertEquals(new VillagerQuarryProgress.Wait("a new stair begins"), work.next(VILLAGE, this.world, STONE, false, false, () -> true));
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("iron branch ends at cut 0: the cell at 4,17,0 lies beside water or lava")),
            this.lines.toString());
        assertEquals(2, new VillagerQuarryStore(db).load().get(VILLAGE).stairDirections().size());
    }

    @Test
    void aCaveEndsTheBranch(final VillagerDatabase db) throws Exception {
        final var cave = this.dugToBottom(db);
        this.blocks.put("4,17,0", "minecraft:cave_air");
        this.blocks.put("4,17,1", "minecraft:cave_air");
        cave.next(VILLAGE, this.world, STONE, false, false, () -> true);
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("opens into a cave at 4,17,0")), this.lines.toString());
    }

    @Test
    void anOpenFloorEndsTheBranch(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        this.blocks.put("4,15,0", "minecraft:air");
        work.next(VILLAGE, this.world, STONE, false, false, () -> true);
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("its floor at 4,15,0 is open")), this.lines.toString());
    }

    @Test
    void aCellStillStandingAfterThreeDigsEndsTheBranch(final VillagerDatabase db) throws Exception {
        final var work = this.dugToBottom(db);
        for (int dig = 0; dig < VillagerIronBranch.TRIES; dig++) {
            assertEquals(this.tunnel(1, 17), this.dig(work));
            work.pass(VILLAGE, this.tunnel(1, 17));
        }
        assertEquals(new VillagerQuarryProgress.Wait("a new stair begins"), work.next(VILLAGE, this.world, STONE, false, false, () -> true));
        assertTrue(this.lines.stream().anyMatch(line -> line.contains("still stands after 3 digs")), this.lines.toString());
    }

    @Test
    void aBodyInTheTunnelFindsItsWayUpTheStair() {
        final var up = VillagerQuarryLayout.wayUp(0, 0, 20, 0, 16, 20, 16, 0, 1).orElseThrow();
        assertEquals(new VillagerQuarryLayout.Cell(2, 17, 0, VillagerQuarryLayout.Part.STAIR), up);
        assertEquals(new VillagerQuarryLayout.Cell(3, 16, 0, VillagerQuarryLayout.Part.BRANCH),
            VillagerQuarryLayout.tunnelEntry(0, 0, 20, 0, 16));
    }

    @Test
    void aWishForIronOrItsGoodsCountsOnlyWhileTheChestsHoldNone() {
        final var smelter = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:raw_iron")), 3, 0, "a smelter needs input to smelt minecraft:iron_ingot");
        assertTrue(VillagerIronWant.wanted(Stream.of(smelter), item -> 0));
        assertFalse(VillagerIronWant.wanted(Stream.of(smelter),
            item -> item.value().equals("minecraft:raw_iron") ? 2 : 0));
        assertFalse(VillagerIronWant.wanted(Stream.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:iron_ingot")), 3, 0, "trade")), item -> 0));
        // Goods the crafter makes from iron count, a want too (live 2026-12-01 on the test server: the crafter's own ingot need
        // lasted seconds, the weaver's shears and the guard's shield lasted).
        assertTrue(VillagerIronWant.wanted(Stream.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:bucket")), 1, 0, "a farmer needs a bucket")), item -> 0));
        assertTrue(VillagerIronWant.wanted(Stream.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.ARMOR,
            List.of(new ItemKey("minecraft:shield")), 1, 0, "a guard wants a shield")), item -> 0));
        assertFalse(VillagerIronWant.wanted(Stream.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:shears")), 1, 0, "a weaver needs shears")),
            item -> item.value().equals("minecraft:iron_ingot") ? 2 : 0), "the chests' iron answers it");
        assertFalse(VillagerIronWant.wanted(Stream.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:stone_pickaxe"), new ItemKey("minecraft:iron_pickaxe")), 1, 0,
            "a miner needs a pickaxe")), item -> 0), "a wish a stone pickaxe answers is not iron's");
    }

    /** A progress over a saved quarry whose layout is dug to its last cell, the stair not ended. */
    private VillagerQuarryProgress dugToBottom(final VillagerDatabase db) throws Exception {
        final var store = new VillagerQuarryStore(db);
        final int size = VillagerQuarryLayout.cells(SITE.x(), SITE.z(), SITE.surfaceY(), SITE.direction(), SITE.bottomY()).size();
        store.save(VILLAGE, new VillagerQuarryStore.Quarry(SITE.x(), SITE.z(), SITE.surfaceY(), SITE.direction(), SITE.bottomY(), size, false));
        return new VillagerQuarryProgress(store, this.ground, this.logger);
    }

    private VillagerQuarryLayout.Cell dig(final VillagerQuarryProgress work) {
        return assertInstanceOf(VillagerQuarryProgress.Dig.class, work.next(VILLAGE, this.world, STONE, false, false, () -> true)).cell();
    }

    private void cut(final VillagerQuarryProgress work, final VillagerQuarryLayout.Cell cell) {
        this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), "minecraft:air");
        work.pass(VILLAGE, cell);
        work.queueOres(VILLAGE, this.world, cell, false, false);
    }

    /** The tunnel cell of a column, counted from 1 past the bottom step at x 3. */
    private VillagerQuarryLayout.Cell tunnel(final int column, final int y) {
        return new VillagerQuarryLayout.Cell(3 + column, y, 0, VillagerQuarryLayout.Part.BRANCH);
    }
}
