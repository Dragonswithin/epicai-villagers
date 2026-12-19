package ai.epic.villagers.wall;

import java.util.ArrayList;
import java.util.List;

/**
 * Lays a wall plan out as the block cells its builders fill, in the order they fill them (the maintainer,
 * 2026-10-23: built section by section as stock arrives, always with the village's chosen blocks).
 *
 * <p>Columns go in ring order, each from the bottom up: a {@link VillagerWallPlan.Kind#WALL} column
 * is its fill under {@code baseY}, two base blocks, its top block and, where planned, its light on
 * the top; a {@link VillagerWallPlan.Kind#GATE} column is its fill, the gate at {@code baseY}, the
 * opening above it kept clear ({@link Cell#clearOnly}) and the top block over the opening. A gate
 * faces across the wall, so it opens toward the village and away from it: along x where the ring
 * runs along z there, along z otherwise. {@link VillagerWallPlan.Kind#SKIPPED} columns have no
 * cells. A cell names its piece in the palette's wood; a builder may set a wooden piece in another
 * ("Any wood on hand"; {@link VillagerWallPalette#sameWoodenPiece}). Pure and Bukkit-free.</p>
 */
public final class VillagerWallCells {
    /** Air in a gate's opening. */
    public static final String OPENING = "minecraft:air";

    /**
     * One cell of the wall.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockData the block data the cell holds when built, without states a player does not choose
     * @param column the column's index in the plan
     * @param clearOnly true for a gate's opening, which is only cleared
     */
    public record Cell(int x, int y, int z, String blockData, int column, boolean clearOnly) {
    }

    private VillagerWallCells() {
    }

    /**
     * Lists a plan's cells in build order.
     *
     * @param plan the village's wall plan
     * @return every cell, column by column, bottom up
     */
    public static List<Cell> cells(final VillagerWallPlan plan) {
        final List<Cell> cells = new ArrayList<>();
        final List<VillagerWallPlan.Column> columns = plan.columns();
        final VillagerWallPalette palette = plan.palette();
        for (int index = 0; index < columns.size(); index++) {
            final VillagerWallPlan.Column column = columns.get(index);
            if (column.kind() == VillagerWallPlan.Kind.SKIPPED) {
                continue;
            }
            for (int depth = column.fillBelow(); depth >= 1; depth--) {
                cells.add(new Cell(column.x(), column.baseY() - depth, column.z(), palette.base(), index, false));
            }
            final int y = column.baseY();
            if (column.kind() == VillagerWallPlan.Kind.GATE) {
                cells.add(new Cell(column.x(), y, column.z(), palette.gate() + "[facing=" + gateFacing(columns, index) + "]", index, false));
                cells.add(new Cell(column.x(), y + 1, column.z(), OPENING, index, true));
            } else {
                cells.add(new Cell(column.x(), y, column.z(), palette.base(), index, false));
                cells.add(new Cell(column.x(), y + 1, column.z(), palette.base(), index, false));
            }
            cells.add(new Cell(column.x(), y + 2, column.z(), palette.top(), index, false));
            if (column.light() && column.kind() == VillagerWallPlan.Kind.WALL) {
                cells.add(new Cell(column.x(), y + 3, column.z(), palette.light(), index, false));
            }
        }
        return List.copyOf(cells);
    }

    /** A gate faces across the ring: east or west where the ring runs along z, north or south where it runs along x. */
    static String gateFacing(final List<VillagerWallPlan.Column> columns, final int index) {
        final VillagerWallPlan.Column before = columns.get(Math.floorMod(index - 1, columns.size()));
        final VillagerWallPlan.Column after = columns.get(Math.floorMod(index + 1, columns.size()));
        return Math.abs(after.x() - before.x()) >= Math.abs(after.z() - before.z()) ? "north" : "east";
    }
}
