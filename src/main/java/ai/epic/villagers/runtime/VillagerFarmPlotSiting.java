package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Chooses of what crop and where a village's next farm plot is laid out, and lays it out, for
 * {@link VillagerFarmBuilding}, which calls it for a village with no plot left to build and then builds what was
 * laid out.
 *
 * <p>The crop ({@link #siteNext}): the first crop a farmer of the village carries seed for that no field or plot of
 * it grows; sweet berries for a row of bushes once every crop is grown; and, while the village is short of
 * {@link VillagerFarmBuilding#FIELD_CELLS_PER_RESIDENT} field cells a resident, another plot of the seed carried
 * most. Plots and fields more than {@link VillagerFarmSites#MAX_CLIMB} from the village's height ({@link #far}) do
 * not count for what it lacks near home. With nothing to lay out, the reason is logged and the village looked at
 * again later; a village short of fields near home with no seed has its ring read once a run all the same (a
 * probe, which lays nothing out), so that {@link #nothingNearHome} is known for its gardens.</p>
 *
 * <p>The place: a crop plot is first offered the village's place at water ({@link VillagerFarmWaterPlaces}): a
 * place noted is judged again and laid out, one that no longer holds or lies far from the village's height is
 * dropped, and with the ring not yet read whole the plot waits up to {@link #WATER_WAIT_DAYS} day of the world's
 * time. Otherwise the candidates on the ring outside the wall ({@link VillagerFarmSites#candidates}) are read
 * through Core's ground read, one siting at a time for all villages, and {@link #advance} ends it: a plot is sited
 * from a whole read only, what the ring offers is logged, and a site far from the village's height is laid out only
 * when the village farms nowhere near home and its fields, the far ones counted, fall short; otherwise it looks
 * again after {@link #FAR_ONLY_RETRY_TICKS}.</p>
 *
 * <p>It owns when each village is next looked at ({@link #due}, {@link #putOff}) and what a run has learned of
 * each ring; all of it is memory only, and {@link #stop} forgets the rings read and the times. The plots themselves stay the builder's: this
 * owner reads and adds to them through {@link Plots}. Server-thread only; a ground read is asynchronous in Core and
 * polled.</p>
 */
final class VillagerFarmPlotSiting {
    /** How many Minecraft days a plot due waits for its village's ring to be read whole before an ordinary plot is laid. */
    static final long WATER_WAIT_DAYS = 1L;
    /** Ticks before a village whose ring offered only ground far from its height looks again for a plot near home. */
    static final long FAR_ONLY_RETRY_TICKS = 24_000L;

    /** The builder's record of a village's plots. */
    interface Plots {
        /** @return the village's plots laid out so far, built or not; never null */
        List<VillagerFarmPlotStore.Plot> of(String villageKey);

        /** Adds a plot to the village's record and stores it. */
        void lay(String villageKey, VillagerFarmPlotStore.Plot plot);
    }

    private final WorldSurveyService survey;
    private final VillagerFarmWorkCoordinator farms;
    private final VillagerFarmWaterPlaces water;
    private final Plots plots;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Logger logger;
    private Function<String,java.util.function.BiPredicate<Integer,Integer>> pens=key->(x,z)->false;
    private final Map<String, Long> nextSiteTick = new HashMap<>();
    /** The one siting whose ground read runs in Core; null when none does. */
    private Siting pending;
    /** Villages whose last whole ring read offered no buildable plot within {@link VillagerFarmSites#MAX_CLIMB} of their height. */
    private final Set<String> nothingNearHome = new HashSet<>();
    /** Villages whose ring was read whole in this run, so that it is not read again only to be known. */
    private final Set<String> ringKnown = new HashSet<>();
    /** Until when a village's part-read ring is not said again. */
    private final Map<String, Long> partReadSaid = new HashMap<>();
    /** Whether a village's plot being sited is wanted even far from its height: its fields, the far ones counted, fall short. */
    private final Map<String, Boolean> farWanted = new HashMap<>();

    void reservedByPens(final Function<String,java.util.function.BiPredicate<Integer,Integer>> pens) {
        this.pens=java.util.Objects.requireNonNull(pens,"pens");
    }

    private boolean clearOfPens(final String key, final int minX, final int minZ, final VillagerFarmLayout.Size size) {
        final var reserved=this.pens.apply(key);
        for (int x=minX;x<minX+size.width();x++) {
            for (int z=minZ;z<minZ+size.depth();z++) { if (reserved.test(x,z)) { return false; } }
        }
        return true;
    }

    /**
     * Creates the owner.
     *
     * @param survey Core's world survey, for ground reads of candidate sites
     * @param farms the farm coordinator, for the crops and field cells a village has
     * @param water each village's place for a plot at water
     * @param plots the builder's record of plots
     * @param carried what a resident carries, by item
     * @param logger plugin logger
     */
    VillagerFarmPlotSiting(
        final WorldSurveyService survey,
        final VillagerFarmWorkCoordinator farms,
        final VillagerFarmWaterPlaces water,
        final Plots plots,
        final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Logger logger
    ) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.farms = Objects.requireNonNull(farms, "farms");
        this.water = Objects.requireNonNull(water, "water");
        this.plots = Objects.requireNonNull(plots, "plots");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return whether the village's time to be looked at has come, whatever siting runs */
    boolean past(final String villageKey, final long currentTick) {
        return currentTick >= this.nextSiteTick.getOrDefault(villageKey, Long.MIN_VALUE);
    }

    /** @return whether {@link #siteNext} may be called for the village: no siting runs and its time has come */
    boolean due(final String villageKey, final long currentTick) {
        return this.pending == null && this.past(villageKey, currentTick);
    }

    /** Leaves the village alone until a tick. */
    void putOff(final String villageKey, final long untilTick) {
        this.nextSiteTick.put(villageKey, untilTick);
    }

    /** @return whether the village's last whole ring read offered no buildable plot near its height */
    boolean nothingNearHome(final String villageKey) {
        return this.nothingNearHome.contains(villageKey);
    }

    /** Forgets what this run learned of the rings and when each village is next looked at; a siting under way is dropped. */
    void stop() {
        this.ringKnown.clear();
        this.nothingNearHome.clear();
        this.nextSiteTick.clear();
        this.pending = null;
    }

    /**
     * Lays out, or begins to site, a village's next plot, or says why none is laid out. Call only when {@link #due}.
     *
     * @param key village key
     * @param village the village
     * @param farmers who farms for it
     * @param residents how many residents it has
     * @param currentTick server tick
     */
    void siteNext(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<VillagerResidentView> farmers,
        final int residents,
        final long currentTick
    ) {
        final Optional<String> crop = this.missingCrop(key, village, farmers, residents, true);
        if (crop.isPresent()) {
            this.farWanted.put(key, this.missingCrop(key, village, farmers, residents, false).isPresent());
            this.startSiting(key, village, crop.orElseThrow(), currentTick, false);
        } else if (!this.ringKnown.contains(key) && !farmers.isEmpty() && this.plots.of(key).size() < VillagerFarmBuilding.MAX_PLOTS
            && this.farms.nearFieldCells(key) < residents * VillagerFarmBuilding.FIELD_CELLS_PER_RESIDENT) {
            // Short of fields near home but with no seed to lay a plot out for: the ring is read all the same, once
            // a run, so that a village whose ring offers nothing near its height is known and gets its gardens
            // (live 2026-11-13: a new farmer with empty hands, and no ring read, so no garden plan).
            this.startSiting(key, village, VillagerCropKind.WHEAT.blockKey(), currentTick, true);
        } else {
            this.nextSiteTick.put(key, currentTick + 5 * VillagerFarmBuilding.RETRY_TICKS);
            final boolean seeded = farmers.stream().anyMatch(farmer -> this.carried.apply(farmer.actorId()).entrySet().stream()
                .anyMatch(held -> held.getValue() > 0
                    && (VillagerCropKind.forSeed(held.getKey()).isPresent() || held.getKey().equals(VillagerFarmPlotSteps.BERRIES))));
            final String why = farmers.isEmpty() ? "it has nobody to farm"
                : this.plots.of(key).size() >= VillagerFarmBuilding.MAX_PLOTS ? "it has its " + VillagerFarmBuilding.MAX_PLOTS + " plots"
                : !seeded ? "nobody who farms carries a seed"
                : "its fields are enough for its residents, and it carries no seed of a crop it does not grow";
            this.logger.info("Village " + key + " lays out no farm plot, since " + why + ": " + farmers.size() + " who farm, "
                + this.plots.of(key).size() + " plots, fields grow " + this.farms.crops(key, village.world())
                + ", farmers carry " + farmers.stream().map(farmer -> this.carried.apply(farmer.actorId()).keySet().stream()
                    .filter(item -> VillagerCropKind.forSeed(item).isPresent() || item.equals(VillagerFarmPlotSteps.BERRIES))
                    .toList()).toList() + ".");
        }
    }

    /**
     * The first crop a village's farmer carries seed for that no field or plot of the village grows, as
     * its block key; sweet berries, once every crop is grown, for a row of bushes;
     * and, while the village has fewer than {@link VillagerFarmBuilding#FIELD_CELLS_PER_RESIDENT} field cells a resident,
     * another plot of the seed its farmers carry most (live 2026-10-28: twelve residents sat at food 0).
     */
    private Optional<String> missingCrop(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<VillagerResidentView> farmers,
        final int residents,
        final boolean nearOnly
    ) {
        // Asked for the village's own height only, plots and fields far above or below it do not count: a hill
        // village whose fields all lie far below is still short of one near home.
        final List<VillagerFarmPlotStore.Plot> laid = this.plots.of(key).stream()
            .filter(plot -> !nearOnly || !far(village, plot)).toList();
        if (farmers.isEmpty() || laid.size() >= VillagerFarmBuilding.MAX_PLOTS) {
            return Optional.empty();
        }
        final Set<VillagerCropKind> grown = new java.util.HashSet<>(this.farms.crops(key, village.world()));
        laid.forEach(plot -> VillagerCropKind.forBlock(plot.crop()).ifPresent(grown::add));
        final Map<ItemKey, Integer> carried = new HashMap<>();
        farmers.forEach(farmer -> this.carried.apply(farmer.actorId()).forEach((item, count) -> carried.merge(item, count, Integer::sum)));
        final Optional<String> crop = Arrays.stream(VillagerCropKind.values())
            .filter(kind -> !grown.contains(kind) && carried.getOrDefault(kind.seed(), 0) > 0)
            .map(VillagerCropKind::blockKey)
            .findFirst();
        if (crop.isPresent()) {
            return crop;
        }
        if (carried.getOrDefault(VillagerFarmPlotSteps.BERRIES, 0) > 0
            && laid.stream().noneMatch(plot -> plot.crop().equals(VillagerFarmPlotSteps.BUSH))) {
            return Optional.of(VillagerFarmPlotSteps.BUSH);
        }
        if ((nearOnly ? this.farms.nearFieldCells(key) : this.farms.fieldCells(key)) >= residents * VillagerFarmBuilding.FIELD_CELLS_PER_RESIDENT) {
            return Optional.empty();
        }
        return Arrays.stream(VillagerCropKind.values())
            .filter(kind -> carried.getOrDefault(kind.seed(), 0) > 0)
            .max(java.util.Comparator.comparingInt(kind -> carried.getOrDefault(kind.seed(), 0)))
            .map(VillagerCropKind::blockKey);
    }

    /** Whether a plot lies more than {@link VillagerFarmSites#MAX_CLIMB} above or below its village's height. */
    static boolean far(final VillagerResidentCapture.Village village, final VillagerFarmPlotStore.Plot plot) {
        return Math.abs(plot.site().level() - village.center().getBlockY()) > VillagerFarmSites.MAX_CLIMB;
    }

    private void startSiting(
        final String key, final VillagerResidentCapture.Village village, final String crop, final long currentTick, final boolean probe
    ) {
        this.nextSiteTick.put(key, currentTick + VillagerFarmBuilding.RETRY_TICKS);
        final int cx = village.center().getBlockX();
        final int cz = village.center().getBlockZ();
        final double wallRadius = this.water.wallRadius(village);
        if (!probe && !crop.equals(VillagerFarmPlotSteps.BUSH) && this.water.reads()) {
            VillagerFarmPlotStore.WaterNote note = this.water.note(key);
            if (note != null && note.state() == VillagerFarmPlotStore.WaterState.PLACE && !this.water.holds(village, note.site()).orElse(true)) {
                this.logger.info("Village " + key + "'s place for a plot at water at " + note.site().minX() + "," + note.site().level() + ","
                    + note.site().minZ() + " no longer holds; it is dropped and the ring read again.");
                this.water.drop(key);
                note = null;
            }
            final long fullTime = village.world().getFullTime();
            if (note == null) {
                // The ring was never read whole: the plot waits for that, so the village does not lose its water place
                // because nobody stood near when the plot fell due.
                this.water.keep(key, VillagerFarmPlotStore.WaterNote.waiting(fullTime));
                this.logger.info("Village " + key + "'s next " + crop + " plot waits up to " + WATER_WAIT_DAYS
                    + " day for its ring to be read whole, for a place at water.");
                return;
            }
            final boolean farPlace = note.state() == VillagerFarmPlotStore.WaterState.PLACE
                && Math.abs(note.site().level() - village.center().getBlockY()) > VillagerFarmSites.MAX_CLIMB;
            if (note.state()==VillagerFarmPlotStore.WaterState.PLACE && !this.clearOfPens(key,note.site().minX(),note.site().minZ(),note.site().size())) {
                this.water.drop(key);
            } else if (farPlace) {
                // A place remembered before the climb counted: this plot is an ordinary one, sited below.
                this.logger.info("Village " + key + "'s place for a plot at water at " + note.site().minX() + "," + note.site().level() + ","
                    + note.site().minZ() + " lies " + Math.abs(note.site().level() - village.center().getBlockY())
                    + " blocks from the village's height; it is dropped, and the plot is an ordinary one.");
                this.water.drop(key);
            } else if (note.state() == VillagerFarmPlotStore.WaterState.PLACE) {
                final VillagerFarmSites.Site site = note.site();
                this.water.drop(key);
                this.plots.lay(key, new VillagerFarmPlotStore.Plot(site, crop, false));
                this.logger.info("Village " + key + " lays out a " + crop + " plot at water at " + site.minX() + "," + site.level() + ","
                    + site.minZ() + ": its mouth opens on the water to its " + VillagerFarmSites.side(site.size()) + ", levelling "
                    + note.cost() + ".");
                return;
            }
            if (note.state() == VillagerFarmPlotStore.WaterState.WAITING) {
                if (fullTime - note.sinceFullTime() < WATER_WAIT_DAYS * 24_000L && fullTime >= note.sinceFullTime()) {
                    return;
                }
                // Waited out: an ordinary plot, and the next plot due waits for the ring anew.
                this.logger.info("Village " + key + "'s ring was not read whole in " + WATER_WAIT_DAYS + " day; its next plot is an ordinary one.");
                this.water.drop(key);
            }
        }
        final VillagerFarmLayout.Size size = crop.equals(VillagerFarmPlotSteps.BUSH) ? VillagerFarmLayout.Size.ROW
            : VillagerFarmLayout.size((int) this.plots.of(key).stream()
                .filter(plot -> plot.site().size() != VillagerFarmLayout.Size.ROW).count());
        final int perCandidate = size.width() * size.depth();
        final List<int[]> corners = VillagerFarmSites.candidates(cx, cz, wallRadius, size).stream()
            .limit(GroundReadRequest.MAXIMUM_COLUMNS / perCandidate).toList();
        final Set<Long> seen = new java.util.HashSet<>();
        final List<GroundColumn> columns = new ArrayList<>();
        for (int[] corner : corners) {
            for (int dx = 0; dx < size.width(); dx++) {
                for (int dz = 0; dz < size.depth(); dz++) {
                    if (seen.add(VillagerFarmSites.cell(corner[0] + dx, corner[1] + dz))) {
                        columns.add(new GroundColumn(corner[0] + dx, corner[1] + dz));
                    }
                }
            }
        }
        final ApiResult<GroundReadId> submitted = this.survey.readGround(new GroundReadRequest(
            VillagerOwnership.PLUGIN_KEY, village.world().getUID(), columns.stream().limit(GroundReadRequest.MAXIMUM_COLUMNS).toList()
        ));
        if (submitted.value().isEmpty()) {
            this.logger.info("Village " + key + " farm plot read refused: " + submitted.code() + "; retrying later.");
            return;
        }
        this.pending = new Siting(key, crop, size, corners, submitted.value().orElseThrow(), village.center().getBlockY(), probe);
    }

    /**
     * Ends the ground read of a siting under way, once it has come back: lays the plot out, or says why not.
     *
     * @param currentTick server tick
     */
    void advance(final long currentTick) {
        final Siting current = this.pending;
        if (current == null) {
            return;
        }
        final ApiResult<GroundRead> read = this.survey.groundRead(current.pending);
        if (read.value().isEmpty() || read.value().orElseThrow().state() == GroundReadState.FAILED) {
            this.pending = null;
            return;
        }
        if (read.value().orElseThrow().state() == GroundReadState.READING) {
            return;
        }
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        for (GroundColumnFact fact : read.value().orElseThrow().columns()) {
            if (fact.groundY().isPresent()) {
                ground.put(VillagerFarmSites.cell(fact.x(), fact.z()), new VillagerFarmSites.Ground(fact.groundY().getAsInt(),
                    fact.groundBlock().orElse(""), fact.fluid() == GroundFluid.NONE, fact.trunk().isPresent()));
            }
        }
        final List<VillagerFarmSites.Site> taken = this.plots.of(current.key).stream()
            .map(VillagerFarmPlotStore.Plot::site).toList();
        this.pending = null;
        // A plot is sited from a whole read only: part of a ring gives a different place by what happens to be loaded
        // (live 2026-11-13: two plots laid out a minute apart from reads of 1 and of 4 buildable corners).
        final int asked = read.value().orElseThrow().columns().size();
        if (ground.size() < asked) {
            this.nextSiteTick.put(current.key, currentTick + VillagerFarmBuilding.RETRY_TICKS);
            if (currentTick >= this.partReadSaid.getOrDefault(current.key, Long.MIN_VALUE)) {
                this.partReadSaid.put(current.key, currentTick + FAR_ONLY_RETRY_TICKS);
                this.logger.info("Village " + current.key + "'s ring is read for a " + current.crop + " plot only in part (" + ground.size()
                    + " of " + asked + " columns); the plot is sited once the whole ring is read.");
            }
            return;
        }
        final var corners=current.corners.stream().filter(corner->this.clearOfPens(current.key,corner[0],corner[1],current.size)).toList();
        final Optional<VillagerFarmSites.Site> site = VillagerFarmSites.choose(corners, current.size, ground, taken, current.villageY);
        // What the ring offers, whatever is chosen (Minds, 2026-11-13: a hill village's plots lay seventy blocks below it).
        this.logger.info("Village " + current.key + " plot ring: " + VillagerFarmSites.ring(corners, current.size, ground, taken, current.villageY)
            .map(ring -> ring.buildable() + " buildable corners, levels from y " + ring.lowest() + " to y " + ring.highest()
                + ", nearest to the village's height y " + ring.nearest())
            .orElse("0 buildable corners") + "; the village stands at y " + current.villageY + ".");
        // Whether the whole ring offers a plot within reach of the village's height: gardens are for one that has none.
        if (site.isPresent() && Math.abs(site.orElseThrow().level() - current.villageY) <= VillagerFarmSites.MAX_CLIMB) {
            this.nothingNearHome.remove(current.key);
        } else {
            this.nothingNearHome.add(current.key);
        }
        this.ringKnown.add(current.key);
        if (current.probe) {
            // Read only to know the ring: nothing is laid out with no seed to sow.
            return;
        }
        if (site.isEmpty()) {
            // Said once a day: the ground does not change by the minute.
            this.nextSiteTick.put(current.key, currentTick + FAR_ONLY_RETRY_TICKS);
            this.logger.info("Village " + current.key + " found no site for a " + current.crop + " plot outside its wall.");
            return;
        }
        final boolean farSite = Math.abs(site.orElseThrow().level() - current.villageY) > VillagerFarmSites.MAX_CLIMB;
        final boolean nearKnown = this.farms.nearFieldCells(current.key) > 0 || this.plots.of(current.key).stream()
            .anyMatch(plot -> plot.built() && Math.abs(plot.site().level() - current.villageY) <= VillagerFarmSites.MAX_CLIMB);
        if (farSite && (nearKnown || !this.farWanted.getOrDefault(current.key, true))) {
            // A far plot would be left alone by the rule that sends nobody far once the village farms near home, or
            // only its lack of fields near home asked for it: nothing is laid out, and it looks again a day later.
            this.nextSiteTick.put(current.key, currentTick + FAR_ONLY_RETRY_TICKS);
            this.logger.info("Village " + current.key + " lays out no " + current.crop + " plot: its ring has no buildable ground within "
                + VillagerFarmSites.MAX_CLIMB + " blocks of its height y " + current.villageY + (nearKnown
                    ? ", and nobody is sent farther since it farms near home." : ", and with its fields farther off it has enough."));
            return;
        }
        this.plots.lay(current.key, new VillagerFarmPlotStore.Plot(site.orElseThrow(), current.crop, false));
        this.logger.info("Village " + current.key + " lays out a " + current.size.name().toLowerCase(java.util.Locale.ROOT) + " "
            + current.crop + " plot at " + site.orElseThrow().minX() + "," + site.orElseThrow().level() + ","
            + site.orElseThrow().minZ() + (Math.abs(site.orElseThrow().level() - current.villageY) > VillagerFarmSites.MAX_CLIMB
                ? ", " + Math.abs(site.orElseThrow().level() - current.villageY) + " blocks "
                    + (site.orElseThrow().level() < current.villageY ? "below" : "above")
                    + " the village: its ring has no buildable ground nearer its height." : "."));
    }

    private record Siting(
        String key, String crop, VillagerFarmLayout.Size size, List<int[]> corners, GroundReadId pending, int villageY, boolean probe
    ) {
    }

    /** One village's plot job: its farmer, what it needs and the step running in Core. */
    /** A need a farmer's job last had: the items, how many, and the tick it lapses. */
}
