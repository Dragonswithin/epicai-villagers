package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.wall.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises immutable root footprints and the fresh native growth decision over each original bill. */
final class VillagerTreeReplantPolicyTest {
    final UUID world=UUID.randomUUID();final String key="minecraft:overworld";
    VillagerTreeBasePolicy.Key tree(int x,int z){return new VillagerTreeBasePolicy.Key(world,key,new VillagerTreeBaseSurvey.Root("minecraft:oak_log",Set.of(new BlockCoordinate(x,64,z)),VillagerTreeBaseSurvey.Shape.SINGLE));}
    VillagerTreeReplantPolicy.Area area(List<VillagerTreeReplantPolicy.Box> boxes,List<VillagerWallPlan> walls){return new VillagerTreeReplantPolicy.Area(world,key,boxes,walls,true);}
    VillagerTreeReplantPolicy.Decision check(VillagerTreeBasePolicy.Key root,VillagerTreeReplantPolicy.Area area,VillagerTreeReplantPolicy.GrowthClearance growth){return VillagerTreeReplantPolicy.check(root,VillagerTreeBasePolicy.replant(root,c->true),Optional.of(area),growth);}
    VillagerWallPlan wall(){return new VillagerWallPlan(VillagerWallShape.SQUARE,VillagerWallPalette.PLAINS,List.of(
        new VillagerWallPlan.Column(-10,-10,64,VillagerWallPlan.Kind.WALL,false,0),new VillagerWallPlan.Column(10,-10,64,VillagerWallPlan.Kind.WALL,false,0),
        new VillagerWallPlan.Column(10,10,64,VillagerWallPlan.Kind.WALL,false,0),new VillagerWallPlan.Column(-10,10,64,VillagerWallPlan.Kind.WALL,false,0)));}
    @Test void establishedWallInteriorNeverAsksGrowthAndOutsideNeedsPositiveNativeEvidence(){
        var calls=new java.util.concurrent.atomic.AtomicInteger();VillagerTreeReplantPolicy.GrowthClearance yes=(t,b,u)->{calls.incrementAndGet();return Optional.of(true);};
        var area=area(List.of(),List.of(wall()));assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,check(tree(0,0),area,yes));assertEquals(0,calls.get());
        assertEquals(VillagerTreeReplantPolicy.Decision.UNKNOWN,check(tree(30,0),area,VillagerTreeReplantPolicy.UNAVAILABLE));
        assertEquals(VillagerTreeReplantPolicy.Decision.ALLOW,check(tree(30,0),area,yes));
    }
    @Test void beforeWallsActualFarBuildingFootprintAndSmallMarginAreNotACentreRadius(){
        var area=area(List.of(new VillagerTreeReplantPolicy.Box(100,100,110,110)),List.of());
        assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,check(tree(105,105),area,(t,b,u)->Optional.of(true)));
        assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,check(tree(99,105),area,(t,b,u)->Optional.of(true)));
        assertEquals(VillagerTreeReplantPolicy.Decision.ALLOW,check(tree(0,0),area,(t,b,u)->Optional.of(true)));
    }
    @Test void builtUsesOutsideTheWallAndGrowthAcrossAnyKnownDoorPathPlotOrPenRemainProtected(){
        var protectedBox=new VillagerTreeReplantPolicy.Box(100,0,110,10);var area=area(List.of(protectedBox),List.of(wall()));
        assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,check(tree(105,5),area,(t,b,u)->Optional.of(true)));
        assertEquals(VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE,check(tree(90,5),area,(t,b,u)->{assertTrue(u.contains(protectedBox));assertEquals(5,u.size());return Optional.of(false);}));
    }
    @Test void unknownAreaWrongWorldOrIncompleteReadNeverBecomesPermission(){
        var root=tree(30,0);var bill=VillagerTreeBasePolicy.replant(root,c->true);
        assertEquals(VillagerTreeReplantPolicy.Decision.UNKNOWN,VillagerTreeReplantPolicy.check(root,bill,Optional.empty(),(t,b,u)->Optional.of(true)));
        for(var a:List.of(new VillagerTreeReplantPolicy.Area(UUID.randomUUID(),key,List.of(),List.of(wall()),true),new VillagerTreeReplantPolicy.Area(world,"wrong:key",List.of(),List.of(wall()),true),new VillagerTreeReplantPolicy.Area(world,key,List.of(),List.of(wall()),false),area(List.of(),List.of()))){
            assertEquals(VillagerTreeReplantPolicy.Decision.UNKNOWN,check(root,a,(t,b,u)->Optional.of(true)));
        }
    }
    @Test void everyAliasOfAGiantRootIsCheckedNotJustTheChosenFirstCorner(){
        var cells=Set.of(new BlockCoordinate(0,64,0),new BlockCoordinate(1,64,0),new BlockCoordinate(0,64,1),new BlockCoordinate(1,64,1));
        var giant=new VillagerTreeBasePolicy.Key(world,key,new VillagerTreeBaseSurvey.Root("minecraft:spruce_log",cells,VillagerTreeBaseSurvey.Shape.TWO_BY_TWO));
        assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE,check(giant,area(List.of(new VillagerTreeReplantPolicy.Box(2,2,2,2)),List.of()),(t,b,u)->Optional.of(true)));
    }
    @Test void exactDisconnectedPathColumnsDoNotInventABuiltRoadAcrossTheirGap(){
        var area=area(List.of(new VillagerTreeReplantPolicy.Box(0,0,0,0),new VillagerTreeReplantPolicy.Box(20,0,20,0)),List.of());
        assertEquals(VillagerTreeReplantPolicy.Decision.ALLOW,check(tree(10,0),area,(t,b,u)->Optional.of(true)));
        assertEquals(VillagerTreeReplantPolicy.Decision.UNKNOWN,check(tree(10,0),area,(t,b,u)->{throw new IllegalStateException("native envelope unavailable");}));
    }

    @Test void immutableRootColumnsShareOnlyTheFootprintWhileChangedUsesAndGrowthRemainCurrent(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var boxes = new ArrayList<VillagerTreeReplantPolicy.Box>();
        for (int i = 0; i < 32; i++) boxes.add(new VillagerTreeReplantPolicy.Box(100 + i, 5, 100 + i, 5));
        var roots = List.of(tree(-21, 3), tree(23, -4));
        var projection = new VillagerReplantAreaProjection();
        var village = new VillagerReplantAreaProjection.Village("village", List.of(), boxes, List.of(), Optional.empty());
        var actual = new ArrayList<VillagerTreeReplantPolicy.Decision>();
        var expected = new ArrayList<VillagerTreeReplantPolicy.Decision>();
        int[] growthReads = {0};
        VillagerTreeReplantPolicy.GrowthClearance growth = (t, b, u) -> {
            assertEquals(32, u.size());
            return switch (growthReads[0]++ % 3) {
                case 0 -> Optional.of(true);
                case 1 -> Optional.of(false);
                default -> Optional.empty();
            };
        };
        long cold = VillagerForestReadCounts.count(directory.resolve("cold.jfr"),
            VillagerTreeReplantPolicy.Box.class, "contains", () -> {
                for (int pass = 0; pass < 4; pass++) for (var root : roots) {
                    expected.add(check(root, area(boxes, List.of()), growth));
                }
            });
        assertEquals(8, growthReads[0]);
        growthReads[0] = 0;
        long warm = VillagerForestReadCounts.count(directory.resolve("warm.jfr"),
            VillagerTreeReplantPolicy.Box.class, "contains", () -> {
                for (int pass = 0; pass < 4; pass++) for (var root : roots) {
                    var current = projection.current(world, key, List.of(village), List.of());
                    actual.add(check(root, current, growth));
                }
            });
        assertEquals(expected, actual);
        assertEquals(8, growthReads[0]);
        assertEquals(256, cold);
        assertEquals(64, warm);

        boxes.set(31, new VillagerTreeReplantPolicy.Box(-20, 3, -20, 3));
        var revised = new VillagerReplantAreaProjection.Village("village", List.of(), boxes, List.of(), Optional.empty());
        long changed = VillagerForestReadCounts.count(directory.resolve("changed.jfr"),
            VillagerTreeReplantPolicy.Box.class, "contains", () -> {
                var current = projection.current(world, key, List.of(revised), List.of());
                for (int repeat = 0; repeat < 2; repeat++) {
                    assertEquals(VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE, check(roots.getFirst(), current, growth));
                }
                assertEquals(VillagerTreeReplantPolicy.Decision.UNKNOWN, check(roots.getLast(), current, growth));
            });
        assertEquals(64, changed);
        assertEquals(9, growthReads[0]);
        System.out.printf("Forest root box checks old %d, shared %d, changed geometry %d; native growth reads %d/%d%n",
            cold, warm, changed, expected.size(), actual.size());
    }
}
