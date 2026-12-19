package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.ToIntBiFunction;
import java.util.logging.Logger;

/**
 * The frame block of each village's farm plots, for {@link VillagerFarmBuilding}: the village's own by its biome
 * ({@link VillagerFarmLayout#frameBlock}), or a plain block a plot was given instead when its village held none and nobody
 * brought any ("Another plain block"), and the villages whose plot jobs wait on a frame block they hold
 * nowhere (Minds, 2026-11-14: Sandwall's farmer sat at a plot waiting on sandstone, out of the hoe's reach).
 *
 * <p>The builder tells it of a frame block its farmer waited for in vain ({@link #lacked}); on its next village pass ({@link #waitsOn}) the original plot,
 * identified by its persisted corner even across rotation or restart, is framed with the first of {@link VillagerFarmLayout#FALLBACK_FRAMES}
 * the village holds a whole frame's worth of in its read chests and its residents' pockets, counted by the exact item
 * ({@link #frameCounts}; live 2026-11-29 on the test server, Stonefield's plots waited two hours for oak logs: its chests held
 * acacia logs, the host counted the whole log group and an unread chest as "may hold", so each wait was ended as held and
 * learned again), kept in {@link VillagerFarmPlotStore} so a restart neither swaps
 * nor digs it out, and its steps keep any frame block already set ({@link #alsoFrame}); with none of those either, the
 * village starts no plot job and its farmers are nobody's plot farmers ({@link #waiting}) until it holds one. The waits
 * and the plain frames given are both stored, so a restart neither sends a farmer out to learn a wait again nor swaps a
 * frame (villagers-scout, 2026-11-14: Sandwall's starving farmer walked 112 blocks to its plot after a restart). A store
 * that fails is logged and the wait goes on in memory. Server-thread only.</p>
 */
final class VillagerPlotFrames {
    private final VillagerFarmPlotStore store;
    private final Function<VillagerResidentCapture.Village, String> biomes;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Logger logger;
    /**
     * The frame block each village's plot stepped aside for, after its farmer waited {@link VillagerFarmBuilding#WAIT_TICKS}
     * in vain: nobody there brought it. Until the village holds it, or a plain block instead, no plot job starts.
     */
    private final Map<String, VillagerFarmPlotStore.FrameWait> frameLacking = new HashMap<>();
    /** Villages whose plot's wait for its frame block has been said, until the village holds one. */
    private final Set<String> frameLackingSaid = new HashSet<>();
    /** The plain block each plot framed with one instead of its village's own frame block was given, by plot key; stored. */
    private final Map<String, String> plotFrames = new HashMap<>();
    /** How many of an item a village's read chests hold; a frame's worth of anything until the host says. */
    private ToIntBiFunction<VillagerResidentCapture.Village, ItemKey> chestsHold = (village, item) -> Integer.MAX_VALUE;

    /**
     * Reads the plain frames given before.
     *
     * @param store the plot store, which keeps them
     * @param biomes a village's biome key, by which its own frame block is chosen
     * @param carried what a resident carries, by item
     * @param logger where a plain frame given, and a wait, are said
     */
    VillagerPlotFrames(
        final VillagerFarmPlotStore store,
        final Function<VillagerResidentCapture.Village, String> biomes,
        final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.biomes = Objects.requireNonNull(biomes, "biomes");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.plotFrames.putAll(store.loadFrames());
        } catch (IOException failure) {
            logger.warning("Farm plots' frame blocks could not be read (" + failure.getMessage() + "); each is asked for its village's own.");
        }
        try {
            this.frameLacking.putAll(store.loadFrameWaitRecords());
        } catch (IOException failure) {
            logger.warning("Farm plots' waits for a frame block could not be read (" + failure.getMessage() + "); each is learned again.");
        }
    }

    /**
     * @param mayHold whether a village's chests may hold an item, for a fixture that knows no count: an item they may hold
     *     counts as a frame's worth, one they do not as none
     */
    void frameStock(final BiPredicate<VillagerResidentCapture.Village, ItemKey> mayHold) {
        Objects.requireNonNull(mayHold, "mayHold");
        this.chestsHold = (village, item) -> mayHold.test(village, item) ? Integer.MAX_VALUE : 0;
    }

    /** @param held how many of exactly that item a village's read chests hold; another item of its storage group is not counted */
    void frameCounts(final ToIntBiFunction<VillagerResidentCapture.Village, ItemKey> held) {
        this.chestsHold = Objects.requireNonNull(held, "held");
    }

    /**
     * Notes the frame block a village's plot stepped aside for after its farmer waited for it in vain.
     *
     * @param villageKey village cluster key
     * @param site the originating plot
     * @param frame the block it waited for
     */
    void lacked(final String villageKey, final VillagerFarmSites.Site site, final ItemKey frame) {
        final var wait = new VillagerFarmPlotStore.FrameWait(frame.value(), site.minX(), site.minZ());
        this.frameLacking.put(villageKey, wait);
        try {
            this.store.saveFrameWait(villageKey, wait);
        } catch (IOException failure) {
            this.logger.warning("Village " + villageKey + "'s wait for " + frame.value() + " was not kept (" + failure.getMessage()
                + "); after a restart it is learned again.");
        }
    }

    /** Ends a village's wait for a frame block, in memory and in the store. */
    private void ended(final String villageKey) {
        this.frameLacking.remove(villageKey);
        this.frameLackingSaid.remove(villageKey);
        try {
            this.store.forgetFrameWait(villageKey);
        } catch (IOException failure) {
            this.logger.warning("Village " + villageKey + "'s ended wait for a frame block was not forgotten (" + failure.getMessage() + ").");
        }
    }

    /** @return whether a village's plot jobs wait on a frame block, so its farmers are nobody's plot farmers meanwhile */
    boolean waiting(final String villageKey) {
        return this.frameLacking.containsKey(villageKey);
    }

    /**
     * @param villageKey village cluster key
     * @return the operator's line when the village's plot jobs wait on a frame block it holds nowhere, empty otherwise
     */
    Optional<String> frameWait(final String villageKey) {
        return Optional.ofNullable(this.frameLacking.get(villageKey)).map(frame -> " farm plots wait for a frame block: a farmer"
            + " waited for " + frame.frame() + " in vain and the village held none of it nor a frame's worth of any of "
            + VillagerFarmLayout.FALLBACK_FRAMES + " when last looked at; no plot job starts and its farmers stay home until it holds one");
    }

    /** Forgets every wait in memory; the waits and the plain frames given stay, stored, and are read at the next start. */
    void stop() {
        this.frameLacking.clear();
        this.frameLackingSaid.clear();
    }

    /**
     * Whether a village's plot jobs wait on a frame block: the one its last plot stepped aside for, after its farmer waited
     * for it in vain, is held nowhere, in its read chests or its residents' pockets. Where the village holds enough of one of
     * {@link VillagerFarmLayout#FALLBACK_FRAMES} for the plot's whole frame instead, the plot is framed with that, which
     * it keeps ("Another plain block"), and its job goes on; a plain block it holds fewer of is passed
     * over, since the plot would only wait again for the rest. A wait is said once, and forgotten once the village holds a block.
     */
    boolean waitsOn(
        final String key, final VillagerResidentCapture.Village village, final VillagerResidentCapture capture,
        final List<VillagerFarmPlotStore.Plot> plots
    ) {
        final var wait = this.frameLacking.get(key);
        if (wait == null) {
            return false;
        }
        final var origin = plots.stream().filter(plot -> !plot.built() && wait.matches(plot.site())).findFirst();
        if (origin.isEmpty() && (wait.plotX() != null || plots.stream().allMatch(VillagerFarmPlotStore.Plot::built))) {
            this.ended(key);
            return false;
        }
        final ItemKey lacked = new ItemKey(wait.frame());
        final java.util.function.ToLongFunction<ItemKey> held = item -> (long) this.chestsHold.applyAsInt(village, item)
            + capture.residents().stream().filter(view -> view.villageKey().equals(key))
                .mapToLong(view -> this.carried.apply(view.actorId()).getOrDefault(item, 0)).sum();
        if (held.applyAsLong(lacked) > 0L) {
            this.ended(key);
            return false;
        }
        // A wait with no plot of its own (stored before plots were named) is released by any plain block, as before.
        final long needed = origin.map(plot -> frameBlocks(plot.site())).orElse(1L);
        final Optional<String> plain = VillagerFarmLayout.FALLBACK_FRAMES.stream()
            .filter(block -> !block.equals(lacked.value()) && held.applyAsLong(new ItemKey(block)) >= needed).findFirst();
        if (plain.isPresent()) {
            if (origin.isEmpty()) {
                // Old waits identify only the village. Release it to observe its next real need.
                this.ended(key);
                return false;
            }
            final var plot = origin.orElseThrow();
            final String plotKey = VillagerFarmBuilding.siteKey(key, plot.site());
            try {
                this.store.resolveFrameWait(key, plotKey, plain.orElseThrow());
            } catch (IOException failure) {
                this.logger.warning("Farm plot " + plotKey + "'s frame decision waits for storage: " + failure.getMessage());
                return true;
            }
            this.plotFrames.put(plotKey, plain.orElseThrow());
            this.frameLacking.remove(key);
            this.frameLackingSaid.remove(key);
            this.logger.info("Farm plot of village " + key + " at " + plot.site().minX() + "," + plot.site().level() + "," + plot.site().minZ()
                + " is framed with " + plain.orElseThrow() + " instead of " + lacked.value() + ": its farmer waited for that in vain"
                + " and the village holds none; the frame stays as built.");
            return false;
        }
        if (this.frameLackingSaid.add(key)) {
            this.logger.info("Farm plot of village " + key + " waits for a frame block: its farmer waited for " + lacked.value()
                + " in vain and the village holds none of it nor a frame's worth (" + needed + ") of any of "
                + VillagerFarmLayout.FALLBACK_FRAMES + ", in its read chests or its"
                + " residents' pockets; no plot job starts and its farmers stay home until it holds one. Its pit digs dirt, or sand"
                + " where it has no dirt ground, while its chests are short of it.");
        }
        return true;
    }

    /** How many blocks a plot's whole frame takes. */
    private static long frameBlocks(final VillagerFarmSites.Site site) {
        return VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
            .filter(cell -> cell.role() == VillagerFarmLayout.Role.FRAME).count();
    }

    /** @return the block a plot is framed with: the plain one it was given instead, else its village's own */
    String frameOf(final String key, final VillagerResidentCapture.Village village, final VillagerFarmSites.Site site) {
        return this.plotFrames.getOrDefault(VillagerFarmBuilding.siteKey(key, site), VillagerFarmLayout.frameBlock(this.biomes.apply(village)));
    }

    /**
     * @return the blocks a frame cell may already hold and keep besides {@link #frameOf}: on a plot framed with a plain
     *     block, its village's own frame block and every other plain one, so no frame is swapped once set
     */
    Set<String> alsoFrame(final String key, final VillagerResidentCapture.Village village, final VillagerFarmSites.Site site) {
        if (!this.plotFrames.containsKey(VillagerFarmBuilding.siteKey(key, site))) {
            return Set.of();
        }
        final Set<String> kept = new java.util.HashSet<>(VillagerFarmLayout.FALLBACK_FRAMES);
        kept.add(VillagerFarmLayout.frameBlock(this.biomes.apply(village)));
        return Set.copyOf(kept);
    }
}
