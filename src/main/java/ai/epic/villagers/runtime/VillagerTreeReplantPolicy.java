package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.*;

/** the maintainer's no-village-replant rule, then the outside clearance ({@link VillagerTreeGrowthClearance}: a fixed margin from
 * every recorded use, the maintainer's "Wider no-plant margin" of 2026-12-01). */
final class VillagerTreeReplantPolicy {
    static final String REVISION="ken_2026_11_17_no_village_replant";
    static final int BUILT_MARGIN=1; // Controller asked a small margin; actual footprints and doorway corridors already exist.
    record Box(int minX,int minZ,int maxX,int maxZ) {
        Box {if(minX>maxX||minZ>maxZ){throw new IllegalArgumentException("invalid built-area box");}}
        boolean contains(int x,int z,int margin){return (long)x>=((long)minX)-margin&&(long)x<=((long)maxX)+margin
            &&(long)z>=((long)minZ)-margin&&(long)z<=((long)maxZ)+margin;}
    }
    /** Immutable observed footprints. The server thread shares root-column membership and the
     * growth footprint only within this exact area. A replacement area starts with fresh geometry.
     * The outside clearance is asked independently on each eligible check. */
    static final class Area {
        private static final int MAX_ROOT_COLUMNS = 256;
        private final UUID world;
        private final String worldKey;
        private final List<Box> uses;
        private final List<VillagerWallPlan> walls;
        private final boolean reliable;
        private final LinkedHashMap<Long, Boolean> rootColumns = new LinkedHashMap<>(16, 0.75f, true);
        private List<Box> growthUses;

        Area(UUID world, String worldKey, List<Box> uses, List<VillagerWallPlan> walls, boolean reliable) {
            this.world = Objects.requireNonNull(world);
            this.worldKey = Objects.requireNonNull(worldKey);
            this.uses = List.copyOf(uses);
            this.walls = List.copyOf(walls);
            this.reliable = reliable;
        }
        UUID world() { return world; }
        String worldKey() { return worldKey; }
        List<Box> uses() { return uses; }
        List<VillagerWallPlan> walls() { return walls; }
        boolean reliable() { return reliable; }

        boolean protectsRoot(int x, int z) {
            long column = ((long) x << 32) | (z & 0xffffffffL);
            Boolean known = rootColumns.get(column);
            if (known != null) return known;
            boolean protectedUse = walls.stream().anyMatch(wall -> wall.encloses(x, z))
                || uses.stream().anyMatch(box -> box.contains(x, z, BUILT_MARGIN));
            rootColumns.put(column, protectedUse);
            if (rootColumns.size() > MAX_ROOT_COLUMNS) rootColumns.pollFirstEntry();
            return protectedUse;
        }

        List<Box> growthUses() {
            if (walls.isEmpty()) return uses;
            if (growthUses == null) {
                var all = new ArrayList<>(uses);
                for (var wall : walls) for (var column : wall.columns()) {
                    if (column.kind() != VillagerWallPlan.Kind.SKIPPED)
                        all.add(new Box(column.x(), column.z(), column.x(), column.z()));
                }
                growthUses = List.copyOf(all);
            }
            return growthUses;
        }
    }
    enum Decision { ALLOW, INSIDE_VILLAGE, GROWTH_BLOCKS_USE, FORBIDDEN_POLICY, UNKNOWN }
    /** Whether a replant outside the village keeps clear of the given uses; empty means unknown, never permission. */
    @FunctionalInterface interface GrowthClearance {
        Optional<Boolean> clear(VillagerTreeBasePolicy.Key tree,VillagerTreeBasePolicy.Replant bill,List<Box> protectedUses);
    }
    static final GrowthClearance UNAVAILABLE=(tree,bill,uses)->Optional.empty();
    private VillagerTreeReplantPolicy(){ }
    static Decision check(VillagerTreeBasePolicy.Key tree,VillagerTreeBasePolicy.Replant bill,Optional<Area> evidence,GrowthClearance growth) {
        if(evidence.isEmpty()){return Decision.UNKNOWN;}var area=evidence.orElseThrow();
        if(!area.reliable()||!area.world().equals(tree.world())||!area.worldKey().equals(tree.worldKey())||area.uses().isEmpty()&&area.walls().isEmpty()){return Decision.UNKNOWN;}
        for(BlockCoordinate base:tree.root().bases()) {
            // A known recorded built use remains protected even outside an enclosing wall.
            if(area.protectsRoot(base.x(),base.z())){return Decision.INSIDE_VILLAGE;}
        }
        try{return growth.clear(tree,bill,area.growthUses()).map(clear->clear?Decision.ALLOW:Decision.GROWTH_BLOCKS_USE).orElse(Decision.UNKNOWN);}
        catch(RuntimeException unavailable){return Decision.UNKNOWN;}
    }
    static boolean forbidden(Decision decision){return decision==Decision.INSIDE_VILLAGE||decision==Decision.GROWTH_BLOCKS_USE||decision==Decision.FORBIDDEN_POLICY;}
}
