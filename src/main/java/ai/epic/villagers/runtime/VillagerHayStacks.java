package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

/**
 * Reads surface hay piles in the local gathering radius and chooses an open stack cell.
 * The reserve includes piles under leaf canopies. Collection uses tops with air above the bale.
 * All reads run on the server thread in loaded chunks. Crafting owns the single in-flight
 * placement per village and Core owns the block mutation and debit.
 */
final class VillagerHayStacks {
    static final int CAP = 20;
    private static final int MAX_STACK_HEIGHT = 3;
    private static final int RADIUS = VillagerPlantGathering.RADIUS_BLOCKS;

    private VillagerHayStacks() { }

    /** Supplies the tops of real piles so harvesting leaves no floating bales. */
    static VillagerPlantGathering.Plants plants() {
        return new VillagerPlantGathering.Plants() {
            @Override public List<VillagerPlantGathering.Spot> find(World world,Location center,int radius,Set<String> blocks) {
                var spots=new ArrayList<VillagerPlantGathering.Spot>();
                for (int x=center.getBlockX()-radius;x<=center.getBlockX()+radius;x++) {
                    for (int z=center.getBlockZ()-radius;z<=center.getBlockZ()+radius;z++) {
                        if (!within(center,x,z,radius) || !world.isChunkLoaded(x>>4,z>>4)) continue;
                        int surface=top(world,x,z,HeightMap.MOTION_BLOCKING);
                        int y=pileTop(world,x,z,surface);
                        if (exposedHay(world,x,y,z)) {
                            spots.add(new VillagerPlantGathering.Spot(x,y,z,"minecraft:hay_block"));
                        }
                    }
                }
                return spots;
            }

            @Override public boolean ready(World world,VillagerPlantGathering.Spot spot) {
                return world.isChunkLoaded(spot.x()>>4,spot.z()>>4) && exposedHay(world,spot.x(),spot.y(),spot.z());
            }
        };
    }

    static Optional<WorldPosition> placement(VillagerResidentView worker,BiPredicate<Integer,Integer> keepClear) {
        final var world=worker.world();
        final var center=worker.villageCenter();
        Optional<WorldPosition> site=Optional.empty();
        double distance=Double.POSITIVE_INFINITY;
        int bales=0;
        for (int x=center.getBlockX()-RADIUS;x<=center.getBlockX()+RADIUS;x++) {
            for (int z=center.getBlockZ()-RADIUS;z<=center.getBlockZ()+RADIUS;z++) {
                if (!within(center,x,z,RADIUS)) continue;
                if (!world.isChunkLoaded(x>>4,z>>4)) return Optional.empty();
                int y=top(world,x,z,HeightMap.MOTION_BLOCKING);
                int pileTop=pileTop(world,x,z,y);
                int height=0;
                while (pileTop-height>=world.getMinHeight()
                    && world.getBlockAt(x,pileTop-height,z).getType()==Material.HAY_BLOCK) {
                    height++;
                    if (++bales>=CAP) return Optional.empty();
                }
                if (pileTop!=y || height>=MAX_STACK_HEIGHT || keepClear.test(x,z) || y+2>=world.getMaxHeight()
                    || Math.abs(y+1-center.getBlockY())>VillagerPlantGathering.SEED_CLIMB_BLOCKS
                    || !world.getBlockAt(x,y+1,z).getType().isAir() || !world.getBlockAt(x,y+2,z).getType().isAir()) continue;
                if (height==0 && (!within(center,x,z,12) || world.getBlockAt(x,y,z).getType()!=Material.GRASS_BLOCK)) continue;
                final double score=Math.hypot(x+0.5-worker.position().getX(),z+0.5-worker.position().getZ())
                    + (height==0 ? 100.0 : 0.0);
                if (score<distance) {
                    distance=score;
                    site=Optional.of(VillagerWorldPositions.blockCenter(world,x,y+1,z));
                }
            }
        }
        return site;
    }

    private static boolean exposedHay(World world,int x,int y,int z) {
        return y+1<world.getMaxHeight() && world.getBlockAt(x,y,z).getType()==Material.HAY_BLOCK
            && world.getBlockAt(x,y+1,z).getType().isAir();
    }

    private static int pileTop(World world,int x,int z,int surface) {
        return world.getBlockAt(x,surface,z).getType().name().endsWith("_LEAVES")
            ? top(world,x,z,HeightMap.MOTION_BLOCKING_NO_LEAVES) : surface;
    }

    private static int top(World world,int x,int z,HeightMap heightMap) {
        final int y=world.getHighestBlockYAt(x,z,heightMap);
        return y>world.getMinHeight() && world.getBlockAt(x,y,z).getType().isAir() ? y-1 : y;
    }

    private static boolean within(Location center,int x,int z,int radius) {
        final int dx=x-center.getBlockX(),dz=z-center.getBlockZ();
        return dx*dx+dz*dz<=radius*radius;
    }
}
