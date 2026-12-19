package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.bukkit.World;

/** Checks one bounded pen site using loaded ground, without digging, flattening or loading a chunk. */
final class VillagerAnimalPenSites {
    private static final Set<String> SOIL=Set.of("minecraft:grass_block","minecraft:dirt");
    private static final Set<String> CLEAR=Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air",
        "minecraft:short_grass","minecraft:tall_grass","minecraft:fern","minecraft:large_fern");
    record Candidate(Optional<VillagerAnimalPenLayout.Site> site, String detail) { }
    private final VillagerQuarrySites.Ground ground;

    VillagerAnimalPenSites(final VillagerQuarrySites.Ground ground) { this.ground=Objects.requireNonNull(ground,"ground"); }

    /**
     * Checks all enclosed ground and the gate's outside approach. Harmless vegetation can be cleared
     * through normal authorized work later; it is not treated as an already-placed fence. Other blocks,
     * fluids, unknown columns, reserved land and uneven ground leave the candidate unavailable.
     */
    Candidate candidate(final World world, final int minX, final int minZ,
        final double villageY, final BiPredicate<Integer,Integer> keptClear) {
        Objects.requireNonNull(keptClear,"keptClear");
        final var surface=this.ground.surface(world,minX,minZ);
        if (surface.isEmpty()) { return new Candidate(Optional.empty(),"surface_unavailable at="+minX+","+minZ); }
        final int feetY=surface.orElseThrow()+1;
        if (Math.abs(feetY-villageY)>VillagerFarmSites.MAX_CLIMB) {
            return new Candidate(Optional.empty(),"outside_height_band feetY="+feetY+" meanY="+villageY);
        }
        final var site=new VillagerAnimalPenLayout.Site(minX,feetY,minZ);
        if (world!=null && (site.feetY()-1<world.getMinHeight() || site.feetY()+1>=world.getMaxHeight())) {
            return new Candidate(Optional.empty(),"outside_build_height feetY="+feetY);
        }
        for (var column:site.footprint()) {
            final String veto=this.clear(world,column,site.feetY(),keptClear);
            if (!veto.isEmpty()) { return new Candidate(Optional.empty(),veto); }
        }
        final String veto=this.clear(world,site.outsideGate(),site.feetY(),keptClear);
        return veto.isEmpty() ? new Candidate(Optional.of(site),"accepted feetY="+feetY) : new Candidate(Optional.empty(),veto);
    }

    /** Mount entrances need both approach columns and three clear body cells, without terrain changes. */
    Candidate candidate(final World world,final int minX,final int minZ,final double villageY,
        final BiPredicate<Integer,Integer> keptClear,final boolean wide) {
        final var ordinary=this.candidate(world,minX,minZ,villageY,keptClear);
        if(!wide || ordinary.site().isEmpty()) { return ordinary; }
        final var site=ordinary.site().orElseThrow();
        final String approach=this.clear(world,site.approaches(true).getLast(),site.feetY(),keptClear);
        if(!approach.isEmpty()) { return new Candidate(Optional.empty(),approach); }
        final var columns=new java.util.ArrayList<>(site.footprint());columns.addAll(site.approaches(true));
        for(var column:columns) {
            if(this.ground.key(world,column.x(),site.feetY()+2,column.z()).filter(CLEAR::contains).isEmpty()) {
                return new Candidate(Optional.empty(),"mount_headroom_unavailable_or_blocked at="+column.x()+","+column.z()+" y="+(site.feetY()+2));
            }
        }
        return ordinary;
    }

    /** First actual veto, preserving the same short-circuit read order and siting predicates. */
    private String clear(final World world, final VillagerAnimalPenLayout.Column column, final int feetY,
        final BiPredicate<Integer,Integer> keptClear) {
        final String at=" at="+column.x()+","+column.z();
        if (keptClear.test(column.x(),column.z())) { return "reserved_land"+at; }
        final var surface=this.ground.surface(world,column.x(),column.z());
        if (surface.isEmpty()) { return "surface_unavailable"+at; }
        if (surface.orElseThrow()!=feetY-1) { return "uneven_ground"+at+" surfaceY="+surface.orElseThrow()+" expectedY="+(feetY-1); }
        final var support=this.ground.key(world,column.x(),feetY-1,column.z());
        if (support.isEmpty()) { return "support_unavailable"+at+" y="+(feetY-1); }
        if (!SOIL.contains(support.orElseThrow())) { return "support_not_soil"+at+" y="+(feetY-1)+" block="+support.orElseThrow(); }
        final var feet=this.ground.key(world,column.x(),feetY,column.z());
        if (feet.isEmpty()) { return "feet_unavailable"+at+" y="+feetY; }
        if (!CLEAR.contains(feet.orElseThrow())) { return "feet_blocked"+at+" y="+feetY+" block="+feet.orElseThrow(); }
        final var head=this.ground.key(world,column.x(),feetY+1,column.z());
        if (head.isEmpty()) { return "head_unavailable"+at+" y="+(feetY+1); }
        return CLEAR.contains(head.orElseThrow()) ? "" : "head_blocked"+at+" y="+(feetY+1)+" block="+head.orElseThrow();
    }

    /** The first observed support failure, with unavailable reads kept distinct from non-soil. */
    enum Support { PRESENT, UNAVAILABLE, CHANGED }

    /** Rechecks loaded ground and both approach cells when a wide pen uses them. */
    Support support(final World world, final VillagerAnimalPenLayout.Site site, final boolean wide) {
        final var columns=new java.util.ArrayList<>(site.footprint());
        columns.addAll(site.approaches(wide));
        for (var column:columns) {
            final var key=this.ground.key(world,column.x(),site.feetY()-1,column.z());
            if (key.isEmpty()) return Support.UNAVAILABLE;
            if (!SOIL.contains(key.orElseThrow())) return Support.CHANGED;
        }
        return Support.PRESENT;
    }

    boolean supported(final World world, final VillagerAnimalPenLayout.Site site) {
        return this.supported(world,site,false);
    }

    boolean supported(final World world, final VillagerAnimalPenLayout.Site site, final boolean wide) {
        return this.support(world,site,wide)==Support.PRESENT;
    }
}
