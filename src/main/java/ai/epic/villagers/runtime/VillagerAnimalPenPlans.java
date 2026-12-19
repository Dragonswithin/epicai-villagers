package ai.epic.villagers.runtime;

import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.wall.VillagerWallPalette;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.logging.Logger;

/** Plans physical farmer pens before any work, preserving reservations across restart and world reset. */
final class VillagerAnimalPenPlans {
    private static final List<String> ANIMALS=List.of("minecraft:sheep","minecraft:cow","minecraft:pig","minecraft:chicken","minecraft:horse","minecraft:camel");
    private static final int[][] DIRECTIONS={{1,0},{0,1},{-1,0},{0,-1},{1,1},{-1,1},{-1,-1},{1,-1}};
    private final VillagerAnimalPenStore store;
    private final VillagerAnimalPenSites sites;
    private final Function<String,BiPredicate<Integer,Integer>> keptClear;
    private final Function<VillagerResidentCapture.Village,String> biomes;
    private final Logger logger;
    private final Map<UUID,VillagerAnimalPenStore.Plan> plans=new LinkedHashMap<>();
    private final Map<String,Integer> cursors=new HashMap<>();
    private final Map<String,String> decisions=new HashMap<>();
    private long nextCheck;
    private int nextVillage;
    private boolean readable;

    VillagerAnimalPenPlans(final VillagerAnimalPenStore store, final VillagerAnimalPenSites sites,
        final Function<String,BiPredicate<Integer,Integer>> keptClear,
        final Function<VillagerResidentCapture.Village,String> biomes, final Logger logger) {
        this.store=store; this.sites=sites; this.keptClear=keptClear; this.biomes=biomes; this.logger=logger;
        try { store.load().forEach(plan->this.plans.put(plan.id(),plan)); this.readable=true; }
        catch (IOException failure) { logger.warning("Animal-pen plans could not be read; pen work waits: "+failure.getMessage()); }
    }

    boolean readable() { return this.readable; }
    String lastCheck(final String village) { return this.decisions.getOrDefault(village,"not_checked"); }

    private void checked(final String village, final long tick, final String detail) {
        final String value="tick="+tick+" "+detail;
        this.decisions.put(village,value.length()>320 ? value.substring(0,320) : value);
    }
    List<VillagerAnimalPenStore.Plan> all() { return List.copyOf(this.plans.values()); }
    Optional<VillagerAnimalPenStore.Plan> plan(final UUID id) { return Optional.ofNullable(this.plans.get(id)); }

    List<VillagerAnimalPenStore.Plan> plans(final String village) {
        return this.plans.values().stream().filter(plan->plan.village().equals(village))
            .sorted(Comparator.comparing(plan->plan.id().toString())).toList();
    }

    List<int[]> boxes(final String village) {
        return this.plans(village).stream().map(plan->new int[]{plan.site().minX(),plan.site().minZ()-1,
            plan.site().minX()+VillagerAnimalPenLayout.SIDE-1,plan.site().minZ()+VillagerAnimalPenLayout.SIDE-1}).toList();
    }

    /** One village and no more than two bounded candidate footprints per pass; no all-region scan. */
    void tick(final long tick, final VillagerResidentCapture capture) {
        if (!this.readable || !capture.complete() || tick<this.nextCheck) { return; }
        this.nextCheck=tick+100;
        this.decisions.keySet().retainAll(capture.villages().keySet());
        for (var village:capture.villages().values()) {
            if (capture.residents().stream().noneMatch(view->view.villageKey().equals(village.key())
                && VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()))) {
                this.checked(village.key(),tick,"no_crop_farmer");
            }
        }
        final var villages=capture.villages().values().stream().filter(village->capture.residents().stream()
            .anyMatch(view->view.villageKey().equals(village.key()) && VillagerRolePolicyCatalog.isCropFarmerRole(view.resident().owner().professionId())))
            .sorted(Comparator.comparing(VillagerResidentCapture.Village::key)).toList();
        if (villages.isEmpty()) { return; }
        final var village=villages.get(Math.floorMod(this.nextVillage++,villages.size()));
        if (!village.world().isChunkLoaded(village.center().getBlockX()>>4,village.center().getBlockZ()>>4)) {
            this.checked(village.key(),tick,"mean_chunk_unloaded"); return;
        }
        final var existing=this.plans(village.key());
        final Optional<String> animal=ANIMALS.stream().filter(kind->existing.stream().noneMatch(plan->plan.animal().equals(kind))).findFirst();
        if (animal.isEmpty()) { this.checked(village.key(),tick,"all_species_reserved"); return; }
        final var candidates=this.offsets(village);
        if (candidates.isEmpty()) { this.checked(village.key(),tick,"no_candidate_offsets defended_radius="+village.defendedArea().radiusBlocks()); return; }
        final List<String> vetoes=new ArrayList<>();
        final var reserved=this.keptClear.apply(village.key());
        for (int attempt=0;attempt<Math.min(2,candidates.size());attempt++) {
            final int cursor=this.cursors.getOrDefault(village.key(),0);
            final var offset=candidates.get(Math.floorMod(cursor,candidates.size()));
            this.cursors.put(village.key(),cursor==Integer.MAX_VALUE ? 0 : cursor+1);
            final var checked=this.sites.candidate(village.world(),village.center().getBlockX()+offset[0]-3,
                village.center().getBlockZ()+offset[1]-3,village.center().getY(),
                (x,z)->reserved.test(x,z) || existing.stream().anyMatch(plan->plan.site().contains(x,z)
                    || plan.site().approaches(plan.wide()).stream().anyMatch(at->at.x()==x && at.z()==z)),VillagerAnimalPenStore.MOUNTS.contains(animal.orElseThrow()));
            final var site=checked.site();
            if (site.isEmpty()) { vetoes.add("offset="+offset[0]+","+offset[1]+" "+checked.detail()); continue; }
            final var palette=VillagerWallPalette.of(this.biomes.apply(village));
            final var plan=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),village.key(),village.world().getUID(),animal.orElseThrow(),
                site.orElseThrow(),palette.post(),palette.gate(),false,Optional.empty());
            if (this.save(plan)) {
                this.checked(village.key(),tick,"reserved id="+plan.id()+" offsets="+candidates.size()+" checked="+(attempt+1)+" "+checked.detail());
                this.logger.info("Village "+village.key()+" reserves a farmer pen for "+plan.animal()+" at "+plan.site()
                    +"; actual fence/gate materials and Core work are still required.");
            } else { this.checked(village.key(),tick,"plan_save_failed offsets="+candidates.size()+" checked="+(attempt+1)); }
            return;
        }
        this.checked(village.key(),tick,"no_site offsets="+candidates.size()+" checked="+vetoes.size()+" "+String.join("; ",vetoes));
    }

    private List<int[]> offsets(final VillagerResidentCapture.Village village) {
        final List<int[]> offsets=new ArrayList<>();
        final double radius=village.defendedArea().radiusBlocks();
        for (int ring=8;ring+5<=radius;ring+=8) {
            for (int[] direction:DIRECTIONS) {
                final int x=direction[0]*ring,z=direction[1]*ring;
                if (Math.hypot(x,z)+5<=radius) { offsets.add(new int[]{x,z}); }
            }
        }
        return offsets;
    }

    boolean built(final VillagerAnimalPenStore.Plan plan, final boolean built) {
        return this.save(built ? plan.finished() : plan.work(Optional.empty()));
    }

    boolean work(final VillagerAnimalPenStore.Plan plan, final Optional<VillagerAnimalPenStore.Work> work) { return this.save(plan.work(work)); }

    private boolean save(final VillagerAnimalPenStore.Plan plan) {
        try { this.store.save(plan); this.plans.put(plan.id(),plan); return true; }
        catch (IOException failure) { this.logger.warning("Animal-pen reservation could not be saved; work waits: "+failure.getMessage()); return false; }
    }
}
