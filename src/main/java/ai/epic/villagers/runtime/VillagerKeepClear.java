package ai.epic.villagers.runtime;

import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What a village's dug and planted errands keep clear of: the boxes a dirt pit is sited away from ({@link #ofPits}),
 * and the columns a garden is laid out away from ({@link #ofGardens}). Read from the owners that know each thing, each
 * time it is asked. For replant clearance, {@link VillagerReplantAreaProjection} shares assembled
 * geometry only after the current owning inputs are reobserved; the runtime host composes it and hands {@link #ofPits} to
 * {@link VillagerDirtPit} and {@link #ofGardens} to {@link VillagerGardens}. Boxes are {@code minX, minZ, maxX, maxZ}
 * in block columns. Server-thread only.
 */
final class VillagerKeepClear {
    private final Function<String, List<SurveyedBuilding>> buildings;
    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerVillageFeatureCatalog catalog;
    private final Function<String, List<int[]>> plotBoxes;
    private final Function<String, List<VillagerQuarryStore.Quarry>> quarry;
    private final Function<String, List<VillagerDirtPitStore.Pit>> pits;
    private final Function<String, Optional<VillagerWallPlan>> wall;
    private final VillagerReplantAreaProjection replantProjection = new VillagerReplantAreaProjection();
    private Function<String,List<int[]>> animalPens=village->List.of();
    private Function<String,Optional<VillagerVillagePlan>> recordedPaths=village->Optional.empty();
    private Supplier<List<VillagerVillagePlan>> knownPlans=List::of;
    private java.util.function.BooleanSupplier replantRecordsReadable=()->true;
    private Function<String,Optional<VillagerWallPlan>> builtWalls=village->Optional.empty();

    /**
     * @param buildings a village's surveyed buildings ({@link VillagerGatherBuildings#surveyed})
     * @param capture the latest resident capture, for its residents' beds
     * @param catalog the villages' features
     * @param plotBoxes a village's farm plots as boxes ({@link VillagerFarmBuilding#plotBoxes})
     * @param quarry a village's quarries, the ones it left for a new site among them
     * @param pits a village's dirt pits
     * @param wall a village's wall plan, if it has one
     */
    VillagerKeepClear(
        final Function<String, List<SurveyedBuilding>> buildings,
        final Supplier<VillagerResidentCapture> capture,
        final VillagerVillageFeatureCatalog catalog,
        final Function<String, List<int[]>> plotBoxes,
        final Function<String, List<VillagerQuarryStore.Quarry>> quarry,
        final Function<String, List<VillagerDirtPitStore.Pit>> pits,
        final Function<String, Optional<VillagerWallPlan>> wall
    ) {
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.capture = Objects.requireNonNull(capture, "capture");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.plotBoxes = Objects.requireNonNull(plotBoxes, "plotBoxes");
        this.quarry = Objects.requireNonNull(quarry, "quarry");
        this.pits = Objects.requireNonNull(pits, "pits");
        this.wall = Objects.requireNonNull(wall, "wall");
    }

    void animalPens(final Function<String,List<int[]>> animalPens) { this.animalPens=Objects.requireNonNull(animalPens,"animalPens"); }

    /** Existing tracked plan cells only; no route between endpoints is inferred. */
    void recordedPaths(final Function<String,Optional<VillagerVillagePlan>> plans) {
        this.recordedPaths=Objects.requireNonNull(plans,"plans");
    }
    void replantRecords(final Supplier<List<VillagerVillagePlan>> plans,final java.util.function.BooleanSupplier readable) {
        this.knownPlans=Objects.requireNonNull(plans);this.replantRecordsReadable=Objects.requireNonNull(readable);
    }
    void replantWalls(Function<String,Optional<VillagerWallPlan>> observed){this.builtWalls=Objects.requireNonNull(observed);}

    /** Exact known world-wide uses and enclosures. No centre/radius or guessed road between endpoints. */
    Optional<VillagerTreeReplantPolicy.Area> replantArea(final String village) {
        try {
            var residents=this.capture.get();var liveVillages=residents.villages();var current=liveVillages.get(village);
            if (!residents.complete() || current == null || !this.replantRecordsReadable.getAsBoolean()) {
                this.replantProjection.discard();
                return Optional.empty();
            }
            var world=current.world().getUID();var key=current.world().getKey().toString();
            final Set<String> villages=new HashSet<>();villages.add(village);
            liveVillages.values().stream().filter(v->v.world().getUID().equals(world)).forEach(v->villages.add(v.key()));
            var plans=this.knownPlans.get();
            plans.stream().filter(plan->plan.worldId().equals(world)).forEach(plan->villages.add(plan.villageKey()));
            var observed = new ArrayList<VillagerReplantAreaProjection.Village>(villages.size());
            for (String known : villages) {
                observed.add(new VillagerReplantAreaProjection.Village(known, this.buildings.apply(known),
                    VillagerReplantAreaProjection.Village.boxes(this.plotBoxes.apply(known)),
                    VillagerReplantAreaProjection.Village.boxes(this.animalPens.apply(known)), this.builtWalls.apply(known)));
            }
            return Optional.of(this.replantProjection.current(world, key, observed, plans));
        } catch (RuntimeException unavailable) {
            this.replantProjection.discard();
            return Optional.empty();
        }
    }

    /**
     * What a village's dirt pit keeps clear of, as {@code minX, minZ, maxX, maxZ}: its surveyed buildings, its residents'
     * beds, every feature it knows (its chests, bell, well and workstations), its farm plots, tracked dirt-path columns
     * and its quarries, old and new.
     *
     * @param village village cluster key
     * @return the boxes
     */
    List<int[]> ofPits(final String village) {
        final List<int[]> boxes = new ArrayList<>();
        this.buildings.apply(village).forEach(building -> boxes.add(new int[] {
            (int) Math.floor(building.minimum().x()), (int) Math.floor(building.minimum().z()),
            (int) Math.floor(building.maximum().x()), (int) Math.floor(building.maximum().z())}));
        this.capture.get().residents().stream().filter(view -> view.villageKey().equals(village)).forEach(view -> boxes.add(new int[] {
            view.resident().owner().bedX(), view.resident().owner().bedZ(), view.resident().owner().bedX(), view.resident().owner().bedZ()}));
        for (VillagerVillageFeatureKind kind : VillagerVillageFeatureKind.values()) {
            this.catalog.features(village, kind).forEach(feature -> boxes.add(new int[] {feature.x(), feature.z(), feature.x(), feature.z()}));
        }
        boxes.addAll(this.plotBoxes.apply(village));
        this.recordedPaths.apply(village)
            .filter(plan -> plan.villageKey().equals(village))
            .filter(plan -> Optional.ofNullable(this.capture.get().villages().get(village))
                .map(current -> current.world().getUID().equals(plan.worldId())).orElse(false))
            .ifPresent(plan -> addPathColumns(plan,boxes));
        boxes.addAll(this.animalPens.apply(village));
        this.quarry.apply(village).forEach(found -> boxes.add(new int[] {found.x() - 8, found.z() - 8, found.x() + 8, found.z() + 8}));
        return boxes;
    }

    /** Compact adjacent exact path columns into row boxes; gaps never become a reserved road. */
    private static void addPathColumns(final VillagerVillagePlan plan,final List<int[]> boxes) {
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || piece.palette().stream().noneMatch(data -> VillagerPlanBlocks.DIRT_PATH.equals(VillagerPlanBlocks.key(data)))) {
                continue;
            }
            final int width=piece.maxX()-piece.minX()+1;
            for (int row=0;row<piece.size();row+=width) {
                int start=-1;
                for (int column=0;column<=width;column++) {
                    final String data=column<width ? piece.blockAt(row+column) : null;
                    final boolean path=data!=null && VillagerPlanBlocks.DIRT_PATH.equals(VillagerPlanBlocks.key(data));
                    if (path && start<0) { start=column; }
                    if (!path && start>=0) {
                        boxes.add(new int[]{piece.minX()+start,piece.z(row),piece.minX()+column-1,piece.z(row)});
                        start=-1;
                    }
                }
            }
        }
    }

    /**
     * Which columns of a village are kept clear of gardens, worked out once for a read: what the dirt pit keeps clear of
     * ({@link #ofPits}), the door's cell and the two before it of every surveyed doorway, the wall's line, and the
     * village's pits with a block round them.
     *
     * @param village village cluster key
     * @return whether a column, by x and z, is kept clear
     */
    BiPredicate<Integer, Integer> ofGardens(final String village) {
        final List<int[]> boxes = new ArrayList<>(this.ofPits(village));
        this.pits.apply(village).forEach(pit -> boxes.add(new int[] {pit.x() - 1, pit.z() - 1,
            pit.x() + VillagerDirtPitLayout.SIDE, pit.z() + VillagerDirtPitLayout.SIDE}));
        final Set<Long> cells = new HashSet<>();
        for (SurveyedBuilding building : this.buildings.apply(village)) {
            for (SurveyedDoorway doorway : building.doorways()) {
                final int doorX = (int) Math.floor(doorway.door().x());
                final int doorZ = (int) Math.floor(doorway.door().z());
                final int stepX = Integer.signum((int) Math.floor(doorway.outside().x()) - doorX);
                final int stepZ = Integer.signum((int) Math.floor(doorway.outside().z()) - doorZ);
                for (int step = 0; step <= 2; step++) {
                    cells.add(((long) (doorX + step * stepX) << 32) | ((doorZ + step * stepZ) & 0xFFFFFFFFL));
                }
            }
        }
        this.wall.apply(village).ifPresent(plan -> plan.columns()
            .forEach(column -> cells.add(((long) column.x() << 32) | (column.z() & 0xFFFFFFFFL))));
        return (x, z) -> cells.contains(((long) x << 32) | (z & 0xFFFFFFFFL))
            || boxes.stream().anyMatch(box -> x >= box[0] && x <= box[2] && z >= box[1] && z <= box[3]);
    }
}
