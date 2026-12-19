package ai.epic.villagers.wall;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Lays out the light posts inside a village's wall, so no dark ground is left where a mob could spawn
 * (inside the wall, light posts of the village's own style light the ground).
 *
 * <p>Candidate posts stand on a square grid {@link #SPACING} blocks apart around the village center,
 * out to {@link #MARGIN_BLOCKS} inside the wall's radius (the wall's own lights cover its foot). A
 * torch's light falls by one a block, and a block-light of zero is what a mob needs to spawn, so a
 * post three fences high with its light on top lights every ground cell within half a grid step
 * each way. A candidate is kept only where its column's ground is natural ground with nothing
 * standing in the water ({@link Ground}): never on a path, a floor, a field or a trunk. Each post is
 * {@link #FENCES} of the palette's post block from one above the ground, with the palette's light on
 * top. Pure and Bukkit-free.</p>
 */
public final class VillagerLightPostLayout {
    /** Blocks between neighbouring posts along x and along z. */
    public static final int SPACING = 8;
    /** How far inside the wall's radius the last posts stand. */
    public static final int MARGIN_BLOCKS = 4;
    /** Fence blocks under each post's light. */
    public static final int FENCES = 3;
    /** Ground a post may stand on. */
    public static final Set<String> NATURAL_GROUND = Set.of(
        "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:sand",
        "minecraft:red_sand", "minecraft:snow_block", "minecraft:gravel", "minecraft:stone", "minecraft:mud"
    );

    /**
     * What a column's ground read shows.
     *
     * @param x block x
     * @param z block z
     * @param groundY the ground block's y
     * @param groundBlock the ground block's key
     * @param dry whether no fluid stands on it
     * @param trunk whether a tree trunk stands on it
     */
    public record Ground(int x, int z, int groundY, String groundBlock, boolean dry, boolean trunk) {
    }

    private VillagerLightPostLayout() {
    }

    /**
     * Lists the candidate post columns around a village.
     *
     * @param centerX village center x
     * @param centerZ village center z
     * @param wallRadius the wall's radius in blocks
     * @return grid columns, x then z
     */
    public static List<int[]> candidates(final int centerX, final int centerZ, final double wallRadius) {
        final List<int[]> columns = new ArrayList<>();
        final double reach = wallRadius - MARGIN_BLOCKS;
        final int steps = (int) Math.floor(reach / SPACING);
        for (int i = -steps; i <= steps; i++) {
            for (int j = -steps; j <= steps; j++) {
                if (Math.hypot(i * SPACING, j * SPACING) <= reach) {
                    columns.add(new int[] {centerX + i * SPACING, centerZ + j * SPACING});
                }
            }
        }
        return List.copyOf(columns);
    }

    /**
     * Lays the posts that may stand out as cells, column by column, bottom up.
     *
     * @param grounds what each candidate column's ground read shows
     * @param palette the village's palette
     * @param firstColumn the column number the first post's cells carry, after the wall's
     * @return every post's cells
     */
    public static List<VillagerWallCells.Cell> posts(
        final List<Ground> grounds,
        final VillagerWallPalette palette,
        final int firstColumn
    ) {
        final List<VillagerWallCells.Cell> cells = new ArrayList<>();
        int column = firstColumn;
        for (Ground ground : grounds) {
            if (!ground.dry() || ground.trunk() || !NATURAL_GROUND.contains(ground.groundBlock())) {
                continue;
            }
            for (int fence = 1; fence <= FENCES; fence++) {
                cells.add(new VillagerWallCells.Cell(ground.x(), ground.groundY() + fence, ground.z(), palette.post(), column, false));
            }
            cells.add(new VillagerWallCells.Cell(ground.x(), ground.groundY() + FENCES + 1, ground.z(), palette.light(), column, false));
            column++;
        }
        return List.copyOf(cells);
    }
}
