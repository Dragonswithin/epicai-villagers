package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.World;

/**
 * Chooses the next world step of one farm plot cell for {@link VillagerFarmBuilding}, from the blocks
 * in and around it now.
 *
 * <p>A cell is worked bottom-up once its column is clear: anything but air or fluid in the two
 * blocks above the plot's level is dug (plants, snow, logs, ground), except a field crop on farmland
 * in a soil cell (or a dry channel farmed as soil); air or fluid under the level is
 * filled with dirt; then the cell itself becomes its {@link VillagerFarmLayout.Role}: a frame cell
 * the village type's frame block (a dirt frame grown over with grass or mycelium is kept, {@link #DIRT_GROWN_OVER}), a channel cell a water source poured from a bucket (filled first
 * from a cell of the plot's own channel that refills, water within {@link #WATER_SEARCH_BLOCKS} or, failing both, water farther off that
 * {@link VillagerFarWater} knows), a channel cell or the mouth of a plot at
 * water only dug out, since its water runs in from beside the mouth, a soil cell bare dirt or
 * farmland (grass is tilled once, which leaves one or the other; the farm session tills dirt when it
 * has a seed to plant there; a channel cell too, on a plot that gave up on water), a bush cell plain ground planted with sweet berries (the bush above it
 * marks it done). Anything else in the cell is dug first. A cell whose chunk is not
 * loaded has no step; a finished cell has none either, and the caller tells the two apart with
 * {@link Cells#blockData}. Reads only; server-thread only.</p>
 */
final class VillagerFarmPlotSteps {
    static final int WATER_SEARCH_BLOCKS = 24;
    static final ItemKey DIRT = new ItemKey("minecraft:dirt");
    static final ItemKey BERRIES = new ItemKey("minecraft:sweet_berries");
    static final String BUSH = "minecraft:sweet_berry_bush";
    /** What dirt turns into by itself beside grass or mycelium: a dirt frame cell holding it is still a frame. */
    static final java.util.Set<String> DIRT_GROWN_OVER = java.util.Set.of("minecraft:grass_block", "minecraft:mycelium");
    /** Ground a berry bush is planted on. */
    static final java.util.Set<String> BUSH_GROUND = java.util.Set.of(
        "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:rooted_dirt",
        "minecraft:moss_block", "minecraft:farmland"
    );

    /** Reads blocks in loaded chunks, replaceable in tests. */
    public interface Cells {
        /** @return the block data, empty when the chunk is not loaded */
        Optional<String> blockData(World world, int x, int y, int z);

        /** @return the y of the highest motion-blocking block of a column, empty when unloaded */
        Optional<Integer> topY(World world, int x, int z);
    }

    private final Cells cells;
    private final VillagerFarWater farWater;

    /**
     * Creates the chooser.
     *
     * @param cells live block reads
     * @param farWater finds water beyond {@link #WATER_SEARCH_BLOCKS} to carry to a plot
     */
    VillagerFarmPlotSteps(final Cells cells, final VillagerFarWater farWater) {
        this.cells = Objects.requireNonNull(cells, "cells");
        this.farWater = Objects.requireNonNull(farWater, "farWater");
    }

    /** @return the production reader over Paper blocks and heightmaps in loaded chunks */
    public static Cells paper() {
        return new Cells() {
            @Override
            public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4) ? Optional.of(world.getBlockAt(x, y, z).getBlockData().getAsString())
                    : Optional.empty();
            }

            @Override
            public Optional<Integer> topY(final World world, final int x, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4)
                    ? Optional.of(world.getHighestBlockYAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING)) : Optional.empty();
            }
        };
    }

    /**
     * Chooses a cell's next step.
     *
     * @param world the plot's world
     * @param level the plot's level
     * @param cell the cell
     * @param frame the frame block's key, the one placed
     * @param alsoFrame other blocks a frame cell may already hold and keep: its village's own frame block on a plot framed
     *     with a plain one
     * @param site the plot, whose channel or surroundings give water
     * @param dry whether the plot gave up on water, its channel cells farmed as soil instead
     * @return the step, or empty when the cell is done or its chunk is not loaded
     */
    Optional<Step> next(
        final World world,
        final int level,
        final VillagerFarmLayout.Cell cell,
        final String frame,
        final java.util.Set<String> alsoFrame,
        final VillagerFarmSites.Site site,
        final boolean dry
    ) {
        for (int dy = 2; dy >= 1; dy--) {
            final Optional<String> above = this.cells.blockData(world, cell.x(), level + dy, cell.z());
            if (above.isEmpty()) {
                return Optional.empty();
            }
            if (cell.role() == VillagerFarmLayout.Role.BUSH && dy == 1 && VillagerPlanBlocks.key(above.orElseThrow()).equals(BUSH)) {
                return Optional.empty();
            }
            // Field discovery can begin tending this soil before the surrounding frame is done.
            // Preserve its crop; otherwise construction and planting repeatedly undo each other.
            if (dy == 1 && (cell.role() == VillagerFarmLayout.Role.SOIL || dry && cell.role() == VillagerFarmLayout.Role.WATER)
                && VillagerCropKind.forBlock(VillagerPlanBlocks.key(above.orElseThrow())).isPresent()
                && this.cells.blockData(world,cell.x(),level,cell.z())
                    .map(VillagerPlanBlocks::key).filter(VillagerCropKind.FARMLAND::equals).isPresent()) {
                continue;
            }
            if (!VillagerPlanBlocks.gone(above.orElseThrow())) {
                return Optional.of(Step.dig(cell.x(), level + dy, cell.z(), VillagerPlanBlocks.key(above.orElseThrow())));
            }
        }
        final Optional<String> below = this.cells.blockData(world, cell.x(), level - 1, cell.z());
        if (below.isEmpty()) {
            return Optional.empty();
        }
        if (VillagerPlanBlocks.gone(below.orElseThrow())) {
            return Optional.of(Step.place(cell.x(), level - 1, cell.z(), DIRT, VillagerPlanBlocks.key(below.orElseThrow())));
        }
        final String now = this.cells.blockData(world, cell.x(), level, cell.z()).orElse("");
        final String key = VillagerPlanBlocks.key(now);
        switch (dry && cell.role() == VillagerFarmLayout.Role.WATER ? VillagerFarmLayout.Role.SOIL : cell.role()) {
            case FRAME -> {
                // A plot framed with a plain block keeps any of its village's own frame block already set, and the other
                // way round: a frame stays as built, with no later swap.
                // A dirt frame grown over is a frame too (live 2026-11-30, the test server, Stonefield: grass spread onto the dirt
                // frame of plot 815,632 and its farmer dug and filled the same cells again for two hours, its ripe wheat
                // unharvested).
                if (framed(key, frame, alsoFrame)) {
                    return Optional.empty();
                }
                return VillagerPlanBlocks.gone(now) ? Optional.of(Step.place(cell.x(), level, cell.z(), new ItemKey(frame), key))
                    : Optional.of(Step.dig(cell.x(), level, cell.z(), key));
            }
            case WATER -> {
                if (key.equals("minecraft:water") && now.contains("level=0")) {
                    return Optional.empty();
                }
                if (!VillagerPlanBlocks.gone(now)) {
                    return Optional.of(Step.dig(cell.x(), level, cell.z(), key));
                }
                return Optional.of(Step.pour(cell.x(), level, cell.z(), key, this.water(world, site, level)));
            }
            case FLOW, MOUTH -> {
                // Dug and left open: the water beside the mouth runs in by itself, so air or water is a finished cell.
                return VillagerPlanBlocks.gone(now) ? Optional.empty() : Optional.of(Step.dig(cell.x(), level, cell.z(), key));
            }
            case BUSH -> {
                if (BUSH_GROUND.contains(key)) {
                    return Optional.of(Step.plant(cell.x(), level, cell.z(), key));
                }
                return VillagerPlanBlocks.gone(now) ? Optional.of(Step.place(cell.x(), level, cell.z(), DIRT, key))
                    : Optional.of(Step.dig(cell.x(), level, cell.z(), key));
            }
            default -> {
                // Bare dirt is a finished soil cell: farmland with no water near and no crop on it turns back to dirt within
                // about a minute, so the farm session tills it with a seed in hand and plants it at once (live 2026-11-12
                // on the test server: a dry plot held two farmland cells however long its farmer tilled).
                if (key.equals(VillagerCropKind.FARMLAND) || key.equals("minecraft:dirt")) {
                    return Optional.empty();
                }
                if (key.equals("minecraft:grass_block")) {
                    return Optional.of(Step.till(cell.x(), level, cell.z(), key));
                }
                return VillagerPlanBlocks.gone(now) ? Optional.of(Step.place(cell.x(), level, cell.z(), DIRT, key))
                    : Optional.of(Step.dig(cell.x(), level, cell.z(), key));
            }
        }
    }

    /**
     * Whether a block already serves as a plot's frame: the frame block, one of the blocks it may keep instead, or, for
     * a dirt frame, dirt grown over ({@link #DIRT_GROWN_OVER}).
     *
     * @param key the block's key, without its states
     * @param frame the frame block's key
     * @param alsoFrame the other blocks the frame keeps
     * @return true when the cell needs no frame work
     */
    static boolean framed(final String key, final String frame, final java.util.Set<String> alsoFrame) {
        return key.equals(frame) || alsoFrame.contains(key) || DIRT.value().equals(frame) && DIRT_GROWN_OVER.contains(key);
    }

    /**
     * A water source to fill a bucket from: a channel cell of the plot's own that refills (a source with two sources
     * beside it; one taken from any other would leave the channel no fuller for the pour), water near the plot and
     * outside it, or water farther off that is carried to it.
     */
    Optional<int[]> water(final World world, final VillagerFarmSites.Site site, final int level) {
        for (VillagerFarmLayout.Cell cell : VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size())) {
            if (cell.role() == VillagerFarmLayout.Role.WATER && this.source(world, cell.x(), level, cell.z())
                && (this.source(world, cell.x() - 1, level, cell.z()) ? 1 : 0) + (this.source(world, cell.x() + 1, level, cell.z()) ? 1 : 0)
                    + (this.source(world, cell.x(), level, cell.z() - 1) ? 1 : 0) + (this.source(world, cell.x(), level, cell.z() + 1) ? 1 : 0) >= 2) {
                return Optional.of(new int[] {cell.x(), level, cell.z()});
            }
        }
        final int cx = site.minX() + site.size().width() / 2;
        final int cz = site.minZ() + site.size().depth() / 2;
        for (int r = 1; r <= WATER_SEARCH_BLOCKS; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    // Not a cell of the plot itself: a pour it took from there it would only give back (villagers-scout,
                    // 2026-11-14: Hollowmead's Alba poured -224,70,-292 and scooped it up again, every two seconds, all day).
                    if (cx + dx >= site.minX() && cx + dx < site.minX() + site.size().width()
                        && cz + dz >= site.minZ() && cz + dz < site.minZ() + site.size().depth()) {
                        continue;
                    }
                    final Optional<Integer> top = this.cells.topY(world, cx + dx, cz + dz);
                    if (top.isPresent() && this.cells.blockData(world, cx + dx, top.orElseThrow(), cz + dz)
                        .filter(data -> data.startsWith("minecraft:water[level=0")).isPresent()) {
                        return Optional.of(new int[] {cx + dx, top.orElseThrow(), cz + dz});
                    }
                }
            }
        }
        return this.farWater.source(world, site);
    }

    private boolean source(final World world, final int x, final int y, final int z) {
        return this.cells.blockData(world, x, y, z).filter(data -> data.startsWith("minecraft:water[level=0")).isPresent();
    }

    /** What a cell's next step does. */
    enum StepKind {
        DIG,
        PLACE,
        TILL,
        POUR,
        PLANT
    }

    /**
     * One step.
     *
     * @param kind what it does
     * @param x block x
     * @param y block y
     * @param z block z
     * @param item the block a place step puts down, or the berries a plant step plants
     * @param expected the block now in the cell
     * @param source where a pour step fills an empty bucket
     */
    record Step(StepKind kind, int x, int y, int z, ItemKey item, String expected, Optional<int[]> source) {
        static Step dig(final int x, final int y, final int z, final String expected) {
            return new Step(StepKind.DIG, x, y, z, null, expected, Optional.empty());
        }

        static Step place(final int x, final int y, final int z, final ItemKey item, final String expected) {
            return new Step(StepKind.PLACE, x, y, z, item, expected, Optional.empty());
        }

        static Step till(final int x, final int y, final int z, final String expected) {
            return new Step(StepKind.TILL, x, y, z, null, expected, Optional.empty());
        }

        static Step plant(final int x, final int y, final int z, final String expected) {
            return new Step(StepKind.PLANT, x, y, z, BERRIES, expected, Optional.empty());
        }

        static Step pour(final int x, final int y, final int z, final String expected, final Optional<int[]> source) {
            return new Step(StepKind.POUR, x, y, z, null, expected, source);
        }
    }
}
