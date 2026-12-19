package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallShape;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerKeepClear}: a pit keeps clear of the village's beds, features, plots and quarry; a garden
 * of all those, the village's pits with a block round them, and its wall's line.
 */
final class VillagerKeepClearTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void replantUsesWorldWideKnownUsesWithoutTreatingAPlannedWallAsBuilt() {
        final var farmer=VillagerResidentViews.view(this.world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var clear=new VillagerKeepClear(village->List.of(),()->VillagerResidentViews.capture(1L,farmer),
            new VillagerVillageFeatureCatalog((kind,w,x,y,z)->new Location(w,x+.5,y,z+.5)),
            village->List.of(new int[]{40,40,44,44}),village->List.of(),village->List.of(),
            village->Optional.of(new VillagerWallPlan(VillagerWallShape.TRIANGLE,VillagerWallPalette.SNOWY,List.of(
                new VillagerWallPlan.Column(90,90,64,VillagerWallPlan.Kind.WALL,false,0)))));
        clear.animalPens(village->List.of(new int[]{50,50,56,56}));
        final var path=new ai.epic.villagers.plan.VillagerVillagePlan.Piece(100,63,100,103,63,100,
            List.of("minecraft:dirt_path","minecraft:grass_block"),new int[]{0,1,1,0},false,"player-owned");
        final var house=new ai.epic.villagers.plan.VillagerVillagePlan.Piece(200,63,200,201,63,200,
            List.of("minecraft:oak_planks"),new int[]{0,0},true,"");
        final var plan=new ai.epic.villagers.plan.VillagerVillagePlan("other-town",this.world.worldId(),List.of(path,house));
        final boolean[] readable={true};clear.replantRecords(()->List.of(plan),()->readable[0]);
        final var area=clear.replantArea("village-a").orElseThrow();
        assertTrue(area.walls().isEmpty(),"a wall plan alone is not an observed enclosure");
        assertTrue(area.uses().stream().anyMatch(box->box.contains(42,42,0)));
        assertTrue(area.uses().stream().anyMatch(box->box.contains(53,53,0)));
        assertTrue(area.uses().stream().anyMatch(box->box.contains(200,200,0)),"other recorded villages remain protected");
        assertTrue(area.uses().stream().anyMatch(box->box.contains(100,100,0)),"player-owned recorded paths are still uses");
        assertFalse(area.uses().stream().anyMatch(box->box.contains(101,100,0)),"no road is invented between recorded endpoints");
        readable[0]=false;assertTrue(clear.replantArea("village-a").isEmpty());
    }

    @Test
    void historicalRootsShareOnlyAnExactlyReobservedAreaAndNativeGrowthStaysLive() {
        var farmer = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(17L, farmer);
        var path = new VillagerVillagePlan.Piece(100, 63, 100, 102, 63, 100,
            List.of("minecraft:dirt_path", "minecraft:grass_block"), new int[]{0, 1, 0}, false, "owned");
        var plans = new ArrayList<>(List.of(new VillagerVillagePlan("other-town", world.worldId(), List.of(path))));
        int[] plot = {40, 40, 43, 43};
        int[] ownerReads = {0};
        boolean[] readable = {true};
        var clear = new VillagerKeepClear(key -> List.of(), () -> capture,
            new VillagerVillageFeatureCatalog((k,w,x,y,z) -> new Location(w,x,y,z)), key -> {
                ownerReads[0]++;
                return key.equals("other-town") ? List.of(plot) : List.of();
            }, key -> List.of(), key -> List.of(), key -> Optional.empty());
        clear.replantRecords(() -> plans, () -> readable[0]);
        var first = clear.replantArea("village-a").orElseThrow();
        var root = new VillagerTreeBasePolicy.Key(world.worldId(), world.world().getKey().toString(),
            new VillagerTreeBaseSurvey.Root("minecraft:oak_log", Set.of(new ai.epic.core.api.world.BlockCoordinate(12,64,12)),
                VillagerTreeBaseSurvey.Shape.SINGLE));
        var bill = VillagerTreeBasePolicy.replant(root, ignored -> true);
        var offered = new ArrayList<List<VillagerTreeReplantPolicy.Box>>();
        for (int i = 0; i < 49; i++) {
            var area = clear.replantArea("village-a");
            assertSame(first, area.orElseThrow(), "unchanged complete geometry is assembled once for the original roots");
            boolean fits = i % 2 == 0;
            assertEquals(fits ? VillagerTreeReplantPolicy.Decision.ALLOW : VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE,
                VillagerTreeReplantPolicy.check(root, bill, area, (t,b,uses) -> {
                    offered.add(uses);
                    return Optional.of(fits);
                }));
        }
        assertEquals(100, ownerReads[0], "both live and recorded villages were reread for every parent");
        assertEquals(49, offered.size());
        offered.forEach(uses -> assertSame(offered.getFirst(), uses));

        // Mutate the same owner array at the same captured tick; this protects a different real root.
        plot[0] = 12; plot[1] = 12;
        var edited = clear.replantArea("village-a");
        assertTrue(first.uses().stream().noneMatch(box -> box.contains(12,12,0)));
        assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,
            VillagerTreeReplantPolicy.check(root, bill, edited, (t,b,uses) -> {throw new AssertionError("inside");}));
        var addedWall = new VillagerWallPlan(VillagerWallShape.SQUARE, VillagerWallPalette.PLAINS, List.of(
            new VillagerWallPlan.Column(-15, 6, 64, VillagerWallPlan.Kind.WALL, false, 0)));
        clear.replantWalls(key -> key.equals("other-town") ? Optional.of(addedWall) : Optional.empty());
        assertEquals(List.of(addedWall), clear.replantArea("village-a").orElseThrow().walls());
        var movedPath = new VillagerVillagePlan.Piece(5, 63, 0, 7, 63, 0,
            List.of("minecraft:dirt_path", "minecraft:grass_block"), new int[]{0,1,0}, false, "owned");
        plans.set(0, new VillagerVillagePlan("other-town", world.worldId(), List.of(movedPath)));
        var moved = clear.replantArea("village-a").orElseThrow();
        assertTrue(moved.uses().stream().anyMatch(box -> box.contains(5,0,0)));
        assertTrue(moved.uses().stream().noneMatch(box -> box.contains(100,100,0)));
        plans.clear();
        var removed = clear.replantArea("village-a").orElseThrow();
        assertTrue(removed.uses().isEmpty());
        assertTrue(removed.walls().isEmpty());
        readable[0] = false;
        assertTrue(clear.replantArea("village-a").isEmpty());
    }

    @Test
    void repeatedReplantReadsReuseExactColumnsAndInvalidateReplacedOrRemovedPlans() {
        final int width = 256, depth = 24, layers = 4;
        final int[] cells = new int[width * depth * layers];
        final BitSet expected = new BitSet(width * depth);
        for (int index = 0; index < cells.length; index++) {
            final int x = index % width, z = index / width % depth, y = index / (width * depth);
            cells[index] = (x + z + y) % 9 == 0 ? y % 2 : VillagerVillagePlan.Piece.UNRECORDED;
            if (cells[index] >= 0) {
                expected.set(index % (width * depth));
            }
        }
        final var palette = List.of("minecraft:dirt_path", "minecraft:dirt_path[snowy=false]");
        final var path = new VillagerVillagePlan.Piece(-width, 61, -depth, -1, 64, -1, palette, cells, false, "owned");
        final var home = new VillagerVillagePlan.Piece(10, 60, 20, 11, 60, 20,
            List.of("minecraft:dirt_path", "minecraft:oak_planks"), new int[] {0, 1}, true, "");
        final UUID worldId = this.world.worldId();
        final var plan = new VillagerVillagePlan("other-town", worldId, List.of(path, home));
        final var geometry = new VillagerReplantPlanGeometry();
        final var first = new ArrayList<VillagerTreeReplantPolicy.Box>();
        geometry.append(List.of(plan), worldId, first);
        final var observed = new BitSet(width * depth);
        final var homeBox = new VillagerTreeReplantPolicy.Box(10, 20, 11, 20);
        for (final var box : first) {
            if (box.equals(homeBox)) { continue; }
            assertEquals(box.minZ(), box.maxZ());
            final int row = (box.minZ() + depth) * width;
            observed.set(row + box.minX() + width, row + box.maxX() + width + 1);
        }
        assertEquals(expected, observed, "every path column at any height, including gaps and untracked paths");
        assertTrue(first.contains(homeBox));
        for (int read = 1; read < 32; read++) {
            final var repeated = new ArrayList<VillagerTreeReplantPolicy.Box>();
            geometry.append(List.of(plan), worldId, repeated);
            assertEquals(first.size(), repeated.size());
            for (int run = 0; run < first.size(); run++) {
                assertSame(first.get(run), repeated.get(run));
            }
        }
        final var replacement = new VillagerVillagePlan.Piece(-2, 63, -2, -1, 63, -2,
            palette, new int[] {-1, 0}, true, "");
        final var revised = plan.with(0, replacement);
        final var after = new ArrayList<VillagerTreeReplantPolicy.Box>();
        geometry.append(List.of(revised), worldId, after);
        assertEquals(List.of(new VillagerTreeReplantPolicy.Box(-1, -2, -1, -2), homeBox), after);
        after.clear();
        geometry.append(List.of(revised), UUID.randomUUID(), after);
        assertTrue(after.isEmpty(), "another world excludes this recorded village");
        geometry.append(List.of(), worldId, after);
        assertTrue(after.isEmpty(), "removing the village removes its footprint");
    }

    @Test
    void recordedPathsAreReservedWithoutBlockingTheWholeStructureBoxOrInventingConnections() {
        final VillagerResidentView farmer = VillagerResidentViews.view(this.world, 10, "farmer",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerKeepClear clear = new VillagerKeepClear(village -> List.of(),
            () -> VillagerResidentViews.capture(1L, farmer), new VillagerVillageFeatureCatalog(
                (kind, observed, x, y, z) -> new Location(observed,x+0.5D,y,z+0.5D)),
            village -> List.of(), village -> List.of(), village -> List.of(), village -> Optional.empty());
        final var piece = new ai.epic.villagers.plan.VillagerVillagePlan.Piece(100,63,100,103,63,101,
            List.of("minecraft:dirt_path", "minecraft:grass_block"), new int[]{0,0,1,-1, 1,-1,0,0}, true, "");
        final var plan = new ai.epic.villagers.plan.VillagerVillagePlan("village-a",this.world.worldId(),List.of(piece));
        clear.recordedPaths(village -> Optional.of(plan));
        assertTrue(clear.ofPits("village-a").stream().anyMatch(box -> box[0]==100 && box[1]==100 && box[2]==101 && box[3]==100));
        assertTrue(clear.ofGardens("village-a").test(100,100));
        assertTrue(clear.ofGardens("village-a").test(103,101));
        assertFalse(clear.ofGardens("village-a").test(102,100), "ordinary ground within the piece is not an invented path");
        assertFalse(clear.ofGardens("village-a").test(101,101), "unrecorded cells stay unknown");
        clear.recordedPaths(village -> Optional.of(new ai.epic.villagers.plan.VillagerVillagePlan(
            "village-a",this.world.worldId(),List.of(piece.untracked("player-owned")))));
        assertFalse(clear.ofGardens("village-a").test(100,100));
        clear.recordedPaths(village -> Optional.of(new ai.epic.villagers.plan.VillagerVillagePlan(
            "village-a",java.util.UUID.randomUUID(),List.of(piece))));
        assertFalse(clear.ofGardens("village-a").test(100,100), "other worlds cannot supply this village's path facts");
    }

    @Test
    void pitsAndGardensKeepClearOfWhatTheVillageHas() {
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observed, x, y, z) -> new Location(observed, x + 0.5D, y, z + 0.5D));
        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 30, 64, 5)), 0L);
        final VillagerKeepClear clear = new VillagerKeepClear(
            village -> List.of(), () -> VillagerResidentViews.capture(1L, baker), catalog,
            village -> List.<int[]>of(new int[] {50, 50, 58, 58}),
            village -> List.of(new VillagerQuarryStore.Quarry(-40, -40, 64, 0, 16, 0, false)),
            village -> List.of(new VillagerDirtPitStore.Pit(1, this.world.worldId(), 70, 70, 64, 0, 0, false, "minecraft:grass_block")),
            village -> Optional.of(new VillagerWallPlan(VillagerWallShape.TRIANGLE, VillagerWallPalette.SNOWY, List.of(
                new VillagerWallPlan.Column(90, 90, 64, VillagerWallPlan.Kind.WALL, false, 0)))));

        final List<int[]> pitBoxes = clear.ofPits("village-a");
        assertTrue(pitBoxes.stream().anyMatch(box -> box[0] == 10 && box[1] == 0), "the baker's bed");
        assertTrue(pitBoxes.stream().anyMatch(box -> box[0] == 30 && box[1] == 5), "the chest");
        assertTrue(pitBoxes.stream().anyMatch(box -> box[0] == 50 && box[3] == 58), "the plot");
        assertTrue(pitBoxes.stream().anyMatch(box -> box[0] == -48 && box[2] == -32), "the quarry and eight blocks round it");

        final BiPredicate<Integer, Integer> garden = clear.ofGardens("village-a");
        assertTrue(garden.test(10, 0) && garden.test(54, 54) && garden.test(-40, -40));
        assertTrue(garden.test(69, 69), "a block round a pit");
        assertTrue(garden.test(90, 90), "the wall's line");
        assertFalse(garden.test(200, 200));
        clear.animalPens(village->List.of(new int[]{120,119,126,126}));
        assertTrue(clear.ofGardens("village-a").test(123,119),"the actual pen gate approach is reserved");
        assertTrue(clear.ofPits("village-a").stream().anyMatch(box->box[0]==120 && box[1]==119),"pits cannot replace a pen either");
    }
}
