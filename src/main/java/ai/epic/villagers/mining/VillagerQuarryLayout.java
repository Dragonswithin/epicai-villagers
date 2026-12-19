package ai.epic.villagers.mining;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The cells a village quarry digs, in order: a stepped open pit, then a staircase down from its
 * floor with short side branches (a pit outside the walls for dirt, stone and
 * coal, then a one-wide stair mine down to about y 16 with short branches).
 *
 * <p>The pit is {@link #PIT_LAYERS} layers, each one block lower and one block narrower on every
 * side than the one above ({@code 7x7}, {@code 5x5}, {@code 3x3}), so every layer is one step from
 * the next and the pit can be walked in and out of. The stair leaves the pit floor's middle toward
 * {@code direction} (away from the village): each step is one block on and one down, and clears the
 * feet, head and the cell above the head, which a body stepping down passes through. Every
 * {@link #BRANCH_SPACING} steps a branch {@link #BRANCH_LENGTH} blocks long and two high runs out to
 * each side. Every {@link #TORCH_SPACING} steps, half way between branches so the torch keeps
 * a side wall to hang on, a {@link Part#TORCH} cell, the step's head cell, comes after its dug
 * cells: a torch is placed there, so a torch's light (14, one less a block) never lets the stair or
 * a branch fall dark enough for mobs. The stair stops once its feet reach {@code bottomY}.
 * {@link #floors} names the block each dug column stands on, a stair step's tread among them: the
 * layout never digs one, and no vein may either, since a missing tread leaves a two-block rise no
 * body can climb (live 2026-11-06: miners following coal took two treads, and residents below them
 * starved in the stair). Ores beside the dug cells and whether a cell may be dug at all are the
 * runtime's to judge ({@link VillagerMineBlocks}). {@link #wayUp} and {@link #wayDown} name the stair step a body
 * walks to next on its way out or down to a cut, and {@link #sameArm} tells one branch arm from another.
 * {@link #ironTunnel} lays out the straight iron branch tunnel that runs on from the stair's bottom step while the
 * village wants iron ("Miners seek ore"), and {@link #mountainTunnel} the same tunnel dug straight
 * into a mountain's slope ("Tunnel into the side"); which of their cells is dug when is the runtime's
 * ({@code VillagerIronBranch}, {@code VillagerMountainIron}). Pure and Bukkit-free.</p>
 */
public final class VillagerQuarryLayout {
    static final int PIT_LAYERS = 3;
    static final int BRANCH_SPACING = 8;
    static final int BRANCH_LENGTH = 4;
    /** Every how many stair steps a torch goes up, so no stretch of the mine is dark enough for mobs. */
    static final int TORCH_SPACING = 4;
    /** How many blocks the iron branch tunnel runs on past the stair's bottom step. */
    public static final int TUNNEL_LENGTH = 48;
    /**
     * Every how many tunnel blocks a torch goes up: a torch's light falls one a block, so torches ten apart leave no
     * block of the tunnel dark enough for mobs.
     */
    static final int TUNNEL_TORCH_SPACING = 10;
    private static final int[][] DIRECTIONS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

    /** Which part of the quarry a cell belongs to. */
    public enum Part {
        /** A cell of the open pit. */
        PIT,
        /** A cell of the stair. */
        STAIR,
        /** A cell of a side branch. */
        BRANCH,
        /** A torch to place, at head height in the stair, once the step's cells are dug. */
        TORCH
    }

    /**
     * One cell to dig.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param part the part it belongs to
     */
    public record Cell(int x, int y, int z, Part part) {
    }

    private VillagerQuarryLayout() {
    }

    /**
     * Lays out a quarry.
     *
     * @param x the pit's middle x
     * @param z the pit's middle z
     * @param surfaceY the top block of the ground at the middle, the first layer dug
     * @param direction 0 east, 1 south, 2 west, 3 north: where the stair leads
     * @param bottomY the lowest feet height the stair reaches
     * @return the cells in digging order
     */
    public static List<Cell> cells(final int x, final int z, final int surfaceY, final int direction, final int bottomY) {
        final List<Cell> cells = new ArrayList<>();
        for (int layer = 0; layer < PIT_LAYERS; layer++) {
            final int half = PIT_LAYERS - layer;
            for (int dz = -half; dz <= half; dz++) {
                for (int dx = -half; dx <= half; dx++) {
                    cells.add(new Cell(x + dx, surfaceY - layer, z + dz, Part.PIT));
                }
            }
        }
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int[] side = DIRECTIONS[Math.floorMod(direction + 1, 4)];
        final int floor = surfaceY - PIT_LAYERS + 1;
        for (int step = 1; floor - step >= bottomY; step++) {
            final int cx = x + ahead[0] * (1 + step);
            final int cz = z + ahead[1] * (1 + step);
            final int feet = floor - step;
            for (int up = 2; up >= 0; up--) {
                cells.add(new Cell(cx, feet + up, cz, Part.STAIR));
            }
            if (step % TORCH_SPACING == TORCH_SPACING / 2) {
                cells.add(new Cell(cx, feet + 1, cz, Part.TORCH));
            }
            if (step % BRANCH_SPACING == 0) {
                for (int sign : new int[] {1, -1}) {
                    for (int out = 1; out <= BRANCH_LENGTH; out++) {
                        for (int up = 1; up >= 0; up--) {
                            cells.add(new Cell(cx + side[0] * out * sign, feet + up, cz + side[1] * out * sign, Part.BRANCH));
                        }
                    }
                }
            }
        }
        return List.copyOf(cells);
    }

    /**
     * Where a body standing in a quarry's stair, one of its branches or its iron tunnel ({@link #ironTunnel}) goes to
     * get out: the stair step at most {@code maxSteps} above it (above the bottom step, from the tunnel), or the middle
     * of the pit floor once that is as near. A position that is not below the pit floor, or not within a branch's
     * length of the stair line or on the tunnel's line, is not in the quarry.
     *
     * @param x the quarry's middle
     * @param z the quarry's middle
     * @param surfaceY the quarry's surface height
     * @param direction the stair's direction
     * @param bottomY the stair's lowest feet level
     * @param px the body's block x
     * @param py the body's feet y
     * @param pz the body's block z
     * @param maxSteps how many steps up one leg may go
     * @return the cell to stand in next, feet level, or empty when the body is not in the quarry below its pit
     */
    public static java.util.Optional<Cell> wayUp(
        final int x, final int z, final int surfaceY, final int direction, final int bottomY,
        final int px, final int py, final int pz, final int maxSteps
    ) {
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int[] side = DIRECTIONS[Math.floorMod(direction + 1, 4)];
        final int floor = surfaceY - PIT_LAYERS + 1;
        final int step = floor - py;
        final int along = (px - x) * ahead[0] + (pz - z) * ahead[1] - 1;
        final int across = Math.abs((px - x) * side[0] + (pz - z) * side[1]);
        final int lastStep = floor - bottomY;
        // A body in the iron tunnel stands on the bottom step's level, past the stair's end and on its line.
        final boolean tunnel = (step == lastStep || step == lastStep - 1) && along > lastStep
            && along <= lastStep + TUNNEL_LENGTH + 1 && across <= 2;
        // A vein followed off a branch may leave the body a block or two beside or above the layout's own cells.
        if (step < 1 || py < bottomY - 2 || !tunnel && (across > BRANCH_LENGTH + 2 || Math.abs(along - step) > 3)) {
            return java.util.Optional.empty();
        }
        final int target = (tunnel ? lastStep : step) - maxSteps;
        return java.util.Optional.of(target < 1 ? new Cell(x, floor, z, Part.PIT)
            : new Cell(x + ahead[0] * (1 + target), floor - target, z + ahead[1] * (1 + target), Part.STAIR));
    }

    /**
     * The iron branch tunnel of a stair dug to its bottom: one wide and two high, running {@link #TUNNEL_LENGTH} blocks
     * straight on from the bottom step in the stair's direction, its floor the bottom step's tread level. Each column's
     * head cell comes before its feet cell, as in a side branch, and every {@link #TUNNEL_TORCH_SPACING} columns,
     * half way, a {@link Part#TORCH} cell at head height follows the column's dug cells. The tunnel's cells are
     * {@link Part#BRANCH} cells; {@link #floors} of them names the tunnel's floor, which no vein takes.
     *
     * @param x the pit's middle x
     * @param z the pit's middle z
     * @param surfaceY the quarry's surface height
     * @param direction the stair's direction
     * @param bottomY the stair's lowest feet height
     * @return the tunnel's cells in digging order; empty when the stair has no step
     */
    public static List<Cell> ironTunnel(final int x, final int z, final int surfaceY, final int direction, final int bottomY) {
        final int floor = surfaceY - PIT_LAYERS + 1;
        final int lastStep = floor - bottomY;
        if (lastStep < 1) {
            return List.of();
        }
        final Cell entry = tunnelEntry(x, z, surfaceY, direction, bottomY);
        return straightTunnel(entry.x(), entry.z(), bottomY, direction);
    }

    /**
     * The tunnel a miner digs straight into a mountain's slope ("Tunnel into the side"), by the same
     * rules as {@link #ironTunnel}: {@link #TUNNEL_LENGTH} columns one wide and two high, head before feet, a
     * {@link Part#TORCH} cell every {@link #TUNNEL_TORCH_SPACING} columns half way. Its first column, the mouth, is the one
     * beside the stand outside the slope; which cell is dug when is the runtime's ({@code VillagerMountainIron}).
     *
     * @param standX the x of the stand outside the mouth
     * @param feetY the stand's feet height, which is the tunnel's feet height
     * @param standZ the z of the stand outside the mouth
     * @param direction 0 east, 1 south, 2 west, 3 north: where the tunnel runs from the stand
     * @return the tunnel's cells in digging order
     */
    public static List<Cell> mountainTunnel(final int standX, final int feetY, final int standZ, final int direction) {
        return straightTunnel(standX, standZ, feetY, direction);
    }

    /** The cells of a straight tunnel whose first column is one on from an origin column, its feet at {@code feetY}. */
    private static List<Cell> straightTunnel(final int originX, final int originZ, final int feetY, final int direction) {
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final List<Cell> cells = new ArrayList<>();
        for (int column = 1; column <= TUNNEL_LENGTH; column++) {
            final int cx = originX + ahead[0] * column;
            final int cz = originZ + ahead[1] * column;
            cells.add(new Cell(cx, feetY + 1, cz, Part.BRANCH));
            cells.add(new Cell(cx, feetY, cz, Part.BRANCH));
            if (column % TUNNEL_TORCH_SPACING == TUNNEL_TORCH_SPACING / 2) {
                cells.add(new Cell(cx, feetY + 1, cz, Part.TORCH));
            }
        }
        return List.copyOf(cells);
    }

    /**
     * The feet cell of a stair's bottom step, from which its iron tunnel ({@link #ironTunnel}) is entered, as a
     * {@link Part#BRANCH} cell so that {@link #wayDown} walks a body down to that step itself.
     *
     * @param x the pit's middle x
     * @param z the pit's middle z
     * @param surfaceY the quarry's surface height
     * @param direction the stair's direction
     * @param bottomY the stair's lowest feet height
     * @return the bottom step's feet cell
     */
    public static Cell tunnelEntry(final int x, final int z, final int surfaceY, final int direction, final int bottomY) {
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int lastStep = surfaceY - PIT_LAYERS + 1 - bottomY;
        return new Cell(x + ahead[0] * (1 + lastStep), bottomY, z + ahead[1] * (1 + lastStep), Part.BRANCH);
    }

    /**
     * Whether two branch cells lie in the same arm: off the same stair step, to the same side. An arm is dug outward,
     * each cell from the one before it, so past a cell left standing the rest of its arm cannot be reached.
     *
     * @param x the quarry's middle
     * @param z the quarry's middle
     * @param direction the stair's direction
     * @param first a branch cell
     * @param second another cell
     * @return true when both are branch cells of one arm
     */
    public static boolean sameArm(final int x, final int z, final int direction, final Cell first, final Cell second) {
        if (first.part() != Part.BRANCH || second.part() != Part.BRANCH) {
            return false;
        }
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int[] side = DIRECTIONS[Math.floorMod(direction + 1, 4)];
        final int alongFirst = (first.x() - x) * ahead[0] + (first.z() - z) * ahead[1];
        final int alongSecond = (second.x() - x) * ahead[0] + (second.z() - z) * ahead[1];
        final int outFirst = (first.x() - x) * side[0] + (first.z() - z) * side[1];
        final int outSecond = (second.x() - x) * side[0] + (second.z() - z) * side[1];
        return alongFirst == alongSecond && Integer.signum(outFirst) == Integer.signum(outSecond) && outFirst != 0;
    }

    /**
     * Where a body going down the stair to dig a cell stands next: the stair step at most {@code maxSteps} below the
     * one it stands on, never past the step the cell is dug from. A stair cell is dug from the step above its own,
     * a branch or torch cell from its own step. Core finds its own way to a goal it has observed; one forty blocks
     * down an unobserved stair it walks toward overland instead (live 2026-11-29 on the test server: Stonefield's miner, sent
     * from the pit mouth to cells at y 41, stood in a pond above them until its dig timed out).
     *
     * @param x the quarry's middle
     * @param z the quarry's middle
     * @param surfaceY the quarry's surface height
     * @param direction the stair's direction
     * @param px the body's block x
     * @param py the body's feet y
     * @param pz the body's block z
     * @param work the cell to dig
     * @param maxSteps how many steps down one leg may go
     * @param nearSteps how many steps from the step it digs from a body needs no further leg
     * @return the feet cell of the step to walk to next; empty when the cell is in the pit, the body stands neither at
     *     the pit's mouth nor in the stair, or it is within {@code nearSteps} of the step the cell is dug from
     */
    public static java.util.Optional<Cell> wayDown(
        final int x, final int z, final int surfaceY, final int direction,
        final int px, final int py, final int pz, final Cell work, final int maxSteps, final int nearSteps
    ) {
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int[] side = DIRECTIONS[Math.floorMod(direction + 1, 4)];
        final int floor = surfaceY - PIT_LAYERS + 1;
        final int column = (work.x() - x) * ahead[0] + (work.z() - z) * ahead[1] - 1;
        final int from = work.part() == Part.STAIR ? column - 1 : column;
        // Core may settle an arrival at the mouth a few blocks above it: that body stands at step 0.
        final int step = Math.max(0, floor - py);
        final int along = (px - x) * ahead[0] + (pz - z) * ahead[1] - 1;
        final int across = Math.abs((px - x) * side[0] + (pz - z) * side[1]);
        if (work.part() == Part.PIT || from < 1 || floor - py < -3 || across > BRANCH_LENGTH + 2 || Math.abs(along - step) > 3
            || from - step <= nearSteps) {
            return java.util.Optional.empty();
        }
        final int target = Math.min(from, step + maxSteps);
        return java.util.Optional.of(new Cell(x + ahead[0] * (1 + target), floor - target, z + ahead[1] * (1 + target), Part.STAIR));
    }

    /**
     * The two pit cells a stair's first step is entered from: the pit floor's cell beside the step, at the floor's feet
     * level, and the one above it. Both must be open before the step is dug, or its top stance lies two below the ground
     * beside it and every way out is a rise no body climbs (Minds, as director, 2026-11-15: Sandwall's miner Valerie
     * dug the first step of a new stair beside a pit cell left standing and was trapped in it for eight hours).
     *
     * @param x the pit's middle x
     * @param z the pit's middle z
     * @param surfaceY the quarry's surface height
     * @param direction the stair's direction
     * @return the floor-level cell, then the one above it
     */
    public static List<Cell> mouth(final int x, final int z, final int surfaceY, final int direction) {
        final int[] ahead = DIRECTIONS[Math.floorMod(direction, 4)];
        final int floor = surfaceY - PIT_LAYERS + 1;
        return List.of(new Cell(x + ahead[0], floor, z + ahead[1], Part.PIT), new Cell(x + ahead[0], floor + 1, z + ahead[1], Part.PIT));
    }

    /**
     * The floor of every column the layout digs: the block under the column's lowest dug cell, with
     * the part of that cell, so a stair step's floor is a {@link Part#STAIR} cell (its tread).
     *
     * @param cells a layout from {@link #cells}
     * @return one floor per dug column, in the order the columns are first dug
     */
    public static List<Cell> floors(final List<Cell> cells) {
        final Map<String, Cell> lowest = new LinkedHashMap<>();
        for (Cell cell : cells) {
            if (cell.part() != Part.TORCH) {
                lowest.merge(cell.x() + "," + cell.z(), cell, (kept, found) -> found.y() < kept.y() ? found : kept);
            }
        }
        return lowest.values().stream().map(cell -> new Cell(cell.x(), cell.y() - 1, cell.z(), cell.part())).toList();
    }
}
