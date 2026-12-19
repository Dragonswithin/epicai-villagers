package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Decides when a built crop plot that was farmed dry gets its channel poured after all, for
 * {@link VillagerFarmBuilding}, which does the digging and pouring ("Also get them crafting
 * buckets they will need to mine iron and smelt it to do that").
 *
 * <p>A plot is dry when it is built, grows a crop, has a channel of its own (not a berry row and not a plot at
 * water) and a channel cell in a loaded chunk holds no water source. Every {@link #CHECK_TICKS} a village with
 * such a plot is looked at: once somebody who farms there carries a water bucket, or an empty bucket with a
 * source to fill it from (the plot's own channel, or open water within
 * {@link VillagerFarWater#REACH_BLOCKS} of it, {@link VillagerFarmPlotSteps#water}), the plot is
 * {@link #due}. Until then the village's first farmer wishes for a bucket ({@link #wishes}): a {@code NEED},
 * which a crafter makes and the storehouse hands out, while the village has the means for one
 * ({@link #means}: a bucket or the iron for one in its chests), otherwise a {@code WANT}, which nobody crafts
 * and a trader may bring. A village whose farmer carries an empty bucket and finds no water to fill it says so;
 * a plot whose pouring was given up ({@link #rest}) is left alone for {@link #REST_TICKS}.</p>
 *
 * <p>State is memory only: a dry channel is read from the world again after a restart. Reads only; no Core
 * request is made here. Server-thread only.</p>
 */
final class VillagerDryPlotWatering {
    /** Ticks between looks at one village's plots. */
    static final long CHECK_TICKS = 1_200L;
    /** How long a plot whose pouring was given up is left alone. */
    static final long REST_TICKS = 12_000L;
    /** The empty bucket first: it is the one a crafter makes and a trader looks to buy. */
    private static final List<ItemKey> BUCKETS = List.of(VillagerFarmBuilding.BUCKET, VillagerFarmBuilding.WATER_BUCKET);

    private final VillagerFarmPlotSteps.Cells cells;
    private final VillagerFarmPlotSteps steps;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Logger logger;
    private Predicate<VillagerResidentCapture.Village> means = village -> false;
    private final Map<String, Long> nextCheckTick = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, ActorId> wishers = new HashMap<>();
    private final Map<String, Boolean> wishNeeded = new HashMap<>();
    private final Map<String, FillSource> fillSources = new HashMap<>();

    /** One plot's source survey for the current village watering interval. */
    private record FillSource(VillagerFarmSites.Site site, boolean available) {}

    /**
     * Creates the owner.
     *
     * @param cells live block reads
     * @param steps the plot step chooser, for where a bucket is filled
     * @param carried what a resident carries, by item
     * @param logger plugin logger
     */
    VillagerDryPlotWatering(
        final VillagerFarmPlotSteps.Cells cells,
        final VillagerFarmPlotSteps steps,
        final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Logger logger
    ) {
        this.cells = Objects.requireNonNull(cells, "cells");
        this.steps = Objects.requireNonNull(steps, "steps");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param means whether a village's chests hold a bucket or the iron for one, so its farmer's wish is a need */
    void means(final Predicate<VillagerResidentCapture.Village> means) {
        this.means = Objects.requireNonNull(means, "means");
    }

    /**
     * Looks at a village's built plots once a look is due.
     *
     * @param key village cluster key
     * @param village the village
     * @param plots its plots
     * @param farmers who farms there
     * @param plotKey names a plot for {@link #rest}
     * @param currentTick server tick
     * @return the dry plot whose channel is to be poured now, if any
     */
    Optional<VillagerFarmPlotStore.Plot> due(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<VillagerFarmPlotStore.Plot> plots,
        final List<VillagerResidentView> farmers,
        final Function<VillagerFarmSites.Site, String> plotKey,
        final long currentTick
    ) {
        if (currentTick < this.nextCheckTick.getOrDefault(key, Long.MIN_VALUE)) {
            return Optional.empty();
        }
        this.nextCheckTick.put(key, currentTick + CHECK_TICKS);
        this.fillSources.remove(key);
        this.restUntil.values().removeIf(until -> until <= currentTick);
        final ActorId before = this.wishers.remove(key);
        final Optional<VillagerFarmPlotStore.Plot> dry = plots.stream()
            .filter(plot -> !this.restUntil.containsKey(plotKey.apply(plot.site())) && this.dry(village.world(), plot)).findFirst();
        if (dry.isEmpty() || farmers.isEmpty()) {
            return Optional.empty();
        }
        final VillagerFarmSites.Site site = dry.orElseThrow().site();
        final String where = site.minX() + "," + site.level() + "," + site.minZ();
        if (farmers.stream().anyMatch(farmer -> this.canWater(farmer, site))) {
            this.logger.info("Village " + key + " has a usable bucket: its dry plot at " + where
                + " is ready for watering.");
            return dry;
        }
        final var emptyBucket = farmers.stream()
            .filter(farmer -> this.carried.apply(farmer.actorId()).getOrDefault(VillagerFarmBuilding.BUCKET, 0) > 0)
            .findFirst();
        if (emptyBucket.isPresent()) {
            this.logger.info("Village " + key + " has a bucket, but " + emptyBucket.orElseThrow().resident().identityName()
                + " finds no open water within " + VillagerFarWater.REACH_BLOCKS
                + " blocks of its plot farmed dry at " + where + " to fill it from; the plot stays dry.");
            return Optional.empty();
        }
        final boolean needed = this.means.test(village);
        this.wishers.put(key, farmers.getFirst().actorId());
        if (!farmers.getFirst().actorId().equals(before) | !Boolean.valueOf(needed).equals(this.wishNeeded.put(key, needed))) {
            this.logger.info("Village " + key + " farms its plot at " + where + " dry: " + farmers.getFirst().resident().identityName()
                + (needed ? " needs a bucket, and the village has one or the iron for one." : " wants a bucket; the village has no iron for one."));
        }
        return Optional.empty();
    }

    /**
     * Reports a farmer's wish for a bucket to water its village's dry plot with.
     *
     * @param actorId a resident
     * @return the wish, empty for anyone else
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return this.wishers.entrySet().stream().filter(entry -> entry.getValue().equals(actorId))
            .map(entry -> new VillagerWish(this.wishNeeded.getOrDefault(entry.getKey(), false) ? VillagerWishKind.NEED : VillagerWishKind.WANT,
                VillagerWishPurpose.BUILDING, BUCKETS, 1, 0, "a farmer waters a plot farmed dry with a bucket"))
            .toList();
    }

    boolean canWater(final VillagerResidentView farmer, final VillagerFarmSites.Site site) {
        final Map<ItemKey, Integer> held = this.carried.apply(farmer.actorId());
        if (held.getOrDefault(VillagerFarmBuilding.WATER_BUCKET, 0) > 0) return true;
        if (held.getOrDefault(VillagerFarmBuilding.BUCKET, 0) == 0) return false;
        return this.fillSources.compute(farmer.villageKey(), (key, known) ->
            known != null && known.site().equals(site) ? known
                : new FillSource(site, this.steps.water(farmer.world(), site, site.level()).isPresent())).available();
    }

    /** Leaves a plot alone for {@link #REST_TICKS}: its pouring was given up. */
    void rest(final String plotKey, final long currentTick) {
        this.restUntil.put(plotKey, currentTick + REST_TICKS);
    }

    /** Forgets everything; the world is read again. */
    void stop() {
        this.nextCheckTick.clear();
        this.restUntil.clear();
        this.wishers.clear();
        this.wishNeeded.clear();
        this.fillSources.clear();
    }

    /** Whether a built crop plot with a channel of its own has a loaded channel cell without a water source. */
    boolean dry(final World world, final VillagerFarmPlotStore.Plot plot) {
        final VillagerFarmSites.Site site = plot.site();
        if (!plot.built() || plot.crop().equals(VillagerFarmPlotSteps.BUSH)) {
            return false;
        }
        return VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
            .filter(cell -> cell.role() == VillagerFarmLayout.Role.WATER)
            .anyMatch(cell -> this.cells.blockData(world, cell.x(), site.level(), cell.z())
                .filter(data -> !data.startsWith("minecraft:water[level=0")).isPresent());
    }
}
