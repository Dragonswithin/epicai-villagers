package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.farm.VillagerGardenGround;
import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGardenTilling}: a farmer with a hoe and seed clears the plant on a planned cell,
 * then hoes it, sows it before hoeing the next, and a cell that is farmland is handed to the field work once; with no
 * seed nothing is hoed; with no
 * hoe the farmer wishes for one; a plan of more than two water cells tills nothing.
 */
final class VillagerGardenTillingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final List<Cell> adopted = new ArrayList<>();
    private final Cell first = new Cell(3, 70, 3);
    private final Cell second = new Cell(4, 70, 3);
    private final VillagerGardenTilling tilling = new VillagerGardenTilling(this.core.worldActions, this.core.navigation, this.core.outcomes(),
        this.core.inventory, this.core.workOutcomes(),
        (world, x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, y == 70 ? "minecraft:grass_block" : "minecraft:air")),
        actorId -> { }, Instant::now, Logger.getLogger("test"));

    private void tick(final long tick, final VillagerGardenGround.Plan plan) {
        this.tilling.tick(tick, VillagerResidentViews.capture(tick, this.farmer), Set.of(), Set.of(), key -> Optional.of(plan),
            (village, cell) -> this.adopted.add(cell));
    }

    private VillagerGardenGround.Plan plan(final int waters) {
        final List<VillagerGardenGround.Placed> placed = new ArrayList<>();
        for (int i = 0; i < waters; i++) {
            placed.add(new VillagerGardenGround.Placed(new Cell(20 + i, 70, 0), List.of()));
        }
        return new VillagerGardenGround.Plan(2, List.of(this.first, this.second), placed, 0, 0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"minecraft:wooden_hoe", "minecraft:copper_hoe"})
    void aFarmerWithHoeAndSeedClearsThenHoesAndATilledCellIsHandedOver(final String tool) {
        this.core.inventory.carry(this.farmer.actorId(), tool, 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 4);
        this.blocks.put("3,71,3", "minecraft:short_grass");
        this.tick(1L, this.plan(0));
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "the plant on the cell first");
        assertEquals("minecraft:short_grass", this.core.worldActions.last().expectedBlockKey());
        assertTrue(this.core.worldActions.last().constraints().naturalBlocksOnly());
        assertEquals(Set.of(this.farmer.actorId()), this.tilling.activeActorIds());

        this.core.worldActions.complete();
        this.blocks.remove("3,71,3");
        this.tick(1L + VillagerGardenTilling.CHECK_TICKS, this.plan(0));
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:grass_block", this.core.worldActions.last().expectedBlockKey());
        assertEquals(tool, this.core.worldActions.last().carriedItem().orElseThrow().value());
        assertEquals(70.0D, Math.floor(this.core.worldActions.last().target().y()));

        this.core.worldActions.complete();
        this.blocks.put("3,70,3", VillagerGardenTilling.FARMLAND);
        this.tick(1L + 2 * VillagerGardenTilling.CHECK_TICKS, this.plan(0));
        assertEquals(List.of(this.first), this.adopted, "handed to the field work");
        // Tilled and bare, it is sown before the next cell is hoed (villagers-scout, 2026-11-14: Greenhollow's dry-tilled
        // cells went back to dirt and were tilled again).
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:wheat_seeds", this.core.worldActions.last().carriedItem().orElseThrow().value());
        assertEquals(VillagerGardenTilling.FARMLAND, this.core.worldActions.last().expectedBlockKey());
        assertEquals(3.5D, this.core.worldActions.last().target().x());

        this.core.worldActions.complete();
        this.blocks.put("3,71,3", "minecraft:wheat");
        this.tick(1L + 3 * VillagerGardenTilling.CHECK_TICKS, this.plan(0));
        assertEquals(List.of(this.first), this.adopted, "handed to the field work once");
        assertEquals("minecraft:grass_block", this.core.worldActions.last().expectedBlockKey(), "then the next cell is hoed");
        assertEquals(4.5D, this.core.worldActions.last().target().x());
    }

    @Test
    void withNoSeedNothingIsHoedAndWithNoHoeItIsWishedFor() {
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wooden_hoe", 1);
        this.tick(1L, this.plan(0));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "tilled ground left unsown goes back to dirt");

        final VillagerCoreApiFixture bare = new VillagerCoreApiFixture();
        final VillagerGardenTilling noHoe = new VillagerGardenTilling(bare.worldActions, bare.navigation, bare.outcomes(), bare.inventory, bare.workOutcomes(),
            (world, x, y, z) -> Optional.of(y == 70 ? "minecraft:grass_block" : "minecraft:air"), actorId -> { }, Instant::now, Logger.getLogger("test"));
        bare.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 4);
        noHoe.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of(), Set.of(), key -> Optional.of(this.plan(0)), (village, cell) -> { });
        assertTrue(bare.worldActions.submissions.isEmpty());
        assertEquals(1, noHoe.wishes(this.farmer.actorId()).size(), "a hoe is wished for");
    }

    @Test
    void aCellWhoseChunkIsNotLoadedIsWalkedToAndNotJudgedFromAfar() {
        final VillagerCoreApiFixture far = new VillagerCoreApiFixture();
        final boolean[] loaded = {false};
        final VillagerGardenTilling walking = new VillagerGardenTilling(far.worldActions, far.navigation, far.outcomes(), far.inventory,
            far.workOutcomes(), (world, x, y, z) -> loaded[0] ? Optional.of(y == 70 ? "minecraft:grass_block" : "minecraft:air") : Optional.empty(),
            actorId -> { }, Instant::now, Logger.getLogger("test"));
        far.inventory.carry(this.farmer.actorId(), "minecraft:wooden_hoe", 1);
        far.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 4);
        walking.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of(), Set.of(), key -> Optional.of(this.plan(0)), (village, cell) -> { });
        assertTrue(far.worldActions.submissions.isEmpty(), "nothing is done to a cell that was not read");
        assertEquals(1, far.navigation.requests.size(), "the farmer walks there to look");
        assertEquals(Set.of(this.farmer.actorId()), walking.activeActorIds());
        assertEquals(3.5D, far.navigation.requests.values().iterator().next().target().x());
    }

    @Test
    void waterIsPlacedFromABucketFilledWhereTheWaterRefills() {
        // Both cells by standing water are tilled already; the plan's one water cell at 20,70,0 is still grass.
        this.blocks.put("3,70,3", VillagerGardenTilling.FARMLAND);
        this.blocks.put("4,70,3", VillagerGardenTilling.FARMLAND);
        final Map<String, String> data = new HashMap<>();
        // A pool of three sources in a row at 10..12,70,5: the middle one has two beside it and refills.
        data.put("10,70,5", "minecraft:water[level=0]");
        data.put("11,70,5", "minecraft:water[level=0]");
        data.put("12,70,5", "minecraft:water[level=0]");
        this.tilling.placeWater(new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final org.bukkit.World world, final int x, final int y, final int z) {
                return Optional.of(data.getOrDefault(x + "," + y + "," + z, y == 70 ? "minecraft:grass_block[snowy=false]" : "minecraft:air"));
            }

            @Override
            public Optional<Integer> topY(final org.bukkit.World world, final int x, final int z) {
                return Optional.of(70);
            }
        }, village -> true);
        final VillagerGardenGround.Plan plan = this.plan(1);

        this.tick(1L, plan);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "with no bucket nothing is dug: no dry pit in a garden");
        assertTrue(this.tilling.wishes(this.farmer.actorId()).stream().anyMatch(wish -> wish.accepted().contains(new ai.epic.core.api.inventory.ItemKey("minecraft:bucket"))),
            "the farmer wishes for a bucket");

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bucket", 1);
        this.tick(1L + VillagerGardenTilling.CHECK_TICKS, plan);
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals(11.5D, this.core.worldActions.last().target().x(), "filled at the source with two beside it, never an end of the pool");
        assertEquals("minecraft:water", this.core.worldActions.last().expectedBlockKey());

        // Filled: the cell is dug, then poured.
        this.core.worldActions.complete();
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:water_bucket", 1);
        this.tick(1L + 2 * VillagerGardenTilling.CHECK_TICKS, plan);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "dug only with the water in hand");
        assertEquals(20.5D, this.core.worldActions.last().target().x());
        this.core.worldActions.complete();
        data.put("20,70,0", "minecraft:air");
        this.tick(1L + 3 * VillagerGardenTilling.CHECK_TICKS, plan);
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals(Optional.of(new ai.epic.core.api.inventory.ItemKey("minecraft:water_bucket")), this.core.worldActions.last().carriedItem());
    }

    @Test
    void aPlanOfMoreThanTwoWaterCellsTillsNothing() {
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wooden_hoe", 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 4);
        this.tick(1L, this.plan(VillagerGardens.MAX_WATERS_UNASKED + 1));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "that count is to be approved first");
    }
}
