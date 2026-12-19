package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.runtime.VillagerQuarrySites.Ground.MissingSurface;
import ai.epic.villagers.runtime.VillagerQuarrySites.Ground.SurfaceBlock;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;

/**
 * Chooses where a village digs a dirt pit, from block reads alone (a small dirt
 * pit outside the wall; Minds: at least 12 blocks from the wall and any gate, outside every
 * village's defended area, never near a house, a path, a farm plot or the quarry, and never beside
 * anything a person made).
 *
 * <p>Candidates lie on the ring where farm plots and the quarry go: in each of eight directions
 * from the village's centre, beyond its wall ({@link VillagerQuarrySites#wallDistance}, the
 * defended radius while it has no wall plan) by {@link #WALL_CLEARANCE_BLOCKS} and beyond its
 * defended area, at three distances; the directions furthest from a gate come first. A village with
 * a pit already tries the squares beside its pits first, so its pits lie together. {@link #choose}
 * returns the first candidate that is not {@code refused} and passes, in this order:</p>
 * <ol>
 * <li>its {@link VillagerDirtPitLayout#SIDE} square is read ({@link VillagerQuarrySites.Ground}: in production
 * {@code VillagerSavedGround}, which reads a chunk nobody loaded from its save through Core), level within one block,
 * and topped by dirt or grass;</li>
 * <li>it lies outside every village's defended area, at least {@link #WALL_CLEARANCE_BLOCKS} from
 * every column of its village's wall, gates included, and {@link #KEEP_CLEAR_BLOCKS} from every
 * box the caller names (houses, beds, feature stand points, farm plots, the quarry, other pits);</li>
 * <li>every block within {@link #SCAN_MARGIN_BLOCKS} of the square, from {@link #SCAN_BELOW}
 * below the surface to {@link #SCAN_ABOVE} above it, is read and
 * {@link VillagerDirtPitLayout#natural}: about five thousand reads, made for one candidate a
 * call.</li>
 * </ol>
 * <p>A village has no dirt ground when every candidate not refused was read and none of them is a square topped by
 * dirt or grass alone, level or not. Then, and only then, the same checks run again with the first one asking for a
 * square topped by sand or red sand instead ({@link VillagerDirtPitLayout#sand}; Minds, 2026-11-14, as director:
 * Sandwall, in desert, had no dirt pit and no frame block a hand could gather), and the pit chosen is a sand pit
 * ({@link Choice#top}). A village whose repairs wait on sand or gravel asks for a square topped by that alone
 * ({@code choose} with a material; "Dig them naturally"). A candidate that fails the third check for a block that is not natural is reported
 * ({@link Choice#refused}) so the caller remembers it; one that only could not be read yet is tried
 * again. A prepared five-by-five square is used only while its saved facts remain current and
 * every covered chunk is still unloaded. The chooser always checks current protection and ranking.
 * A square in a chunk with no save counts as read and not dirt ground, and every unread column or block of a
 * look is asked for at once, so that a reader from saves has it all by a later look. Whether a player was active there
 * is the caller's to ask of Core afterwards. Nothing is generated or loaded. Server-thread only.</p>
 */
public final class VillagerDirtPitSites {
    /** How far a pit keeps from its village's wall and gates, in blocks. */
    static final int WALL_CLEARANCE_BLOCKS = 12;
    /** How far a pit keeps from a house, a bed, a feature, a farm plot, the quarry and another pit, in blocks. */
    static final int KEEP_CLEAR_BLOCKS = 8;
    /** How far around a pit's square every block must be natural, in blocks. */
    static final int SCAN_MARGIN_BLOCKS = 12;
    static final int SCAN_BELOW = 2;
    static final int SCAN_ABOVE = 4;
    /** Further distances tried in each direction, in blocks. */
    static final int[] EXTRA_DISTANCES = {0, 8, 16};
    private static final int[][] DIRECTIONS = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};

    private final VillagerQuarrySites.Ground ground;

    /**
     * Creates the chooser.
     *
     * @param ground ground reads
     */
    public VillagerDirtPitSites(final VillagerQuarrySites.Ground ground) {
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /**
     * A chosen site, or a candidate to remember as refused.
     *
     * @param site the square's corner and surface height, when one passed
     * @param refused the key of a candidate with something a person made nearby, with what it was
     * @param top the block the chosen square is topped by: {@link VillagerDirtPitLayout#DROP}, sand, red sand or gravel
     */
    public record Choice(Optional<int[]> site, Optional<String> refused, Optional<String> why, String top, int unread) {
        static Choice none() {
            return new Choice(Optional.empty(), Optional.empty(), Optional.empty(), VillagerDirtPitLayout.DROP, 0);
        }

        /**
         * No site and nothing to refuse, with why every candidate failed, for the caller to say once, and how many candidates
         * were not read yet: their reads are queued, so a look with some unread is not the last word on the ground.
         */
        static Choice nothingFits(final String why, final int unread) {
            return new Choice(Optional.empty(), Optional.empty(), Optional.of(why), VillagerDirtPitLayout.DROP, unread);
        }
    }

    /** What a candidate square's tops were read as. */
    private enum Tops { UNREAD, DIRT, SAND, GRAVEL, OTHER }

    /** A candidate square's read: what tops it, and its surface height when it is level within a block. */
    record Level(Tops tops, Optional<Integer> surface, String top) {
    }

    /**
     * What a village's siting must keep away from.
     *
     * @param defended every village's defended area, its own among them
     * @param boxes boxes as {@code minX, minZ, maxX, maxZ} to keep {@link #KEEP_CLEAR_BLOCKS} from
     * @param pits the village's pits so far
     * @param refused candidate keys not to try again
     */
    public record Around(List<VillagerDefendedArea> defended, List<int[]> boxes, List<VillagerDirtPitStore.Pit> pits, Set<String> refused) {
    }

    /** @return the key a candidate corner is remembered by */
    public static String key(final World world, final int x, final int z) {
        return world.getUID() + ":" + x + ":" + z;
    }

    /**
     * Chooses a site.
     *
     * @param world the village's world
     * @param centerX the village centre's x
     * @param centerZ the village centre's z
     * @param defendedRadius its defended area's radius
     * @param wall its wall plan, if it has one
     * @param around what to keep away from
     * @return a site, a candidate to refuse, or neither when nothing was read and fit this time
     */
    public Choice choose(
        final World world,
        final int centerX,
        final int centerZ,
        final double defendedRadius,
        final Optional<VillagerWallPlan> wall,
        final Around around
    ) {
        return this.choose(world, centerX, centerZ, defendedRadius, wall, around, null, null, 0L);
    }

    /** The original due pass ranks current candidates and performs all wide clearance and protection checks. */
    Choice choose(final World world, final int centerX, final int centerZ, final double defendedRadius,
                  final Optional<VillagerWallPlan> wall, final Around around, final VillagerPitSurfaceSurveys surveys,
                  final String village, final long tick) {
        return this.choose(world, centerX, centerZ, defendedRadius, wall, around, surveys, village, tick, Optional.empty());
    }

    /**
     * As {@link #choose}, for a pit of one material a village's repairs wait on (in the question dialog:
     * sand and gravel "Dig them naturally" from the nearest natural deposit, like the dirt pit): only a square topped by
     * that material alone is taken, and none is taken where no candidate is.
     *
     * @param material {@code minecraft:sand} or {@code minecraft:gravel}; empty for the ordinary dirt-then-sand choice
     */
    Choice choose(final World world, final int centerX, final int centerZ, final double defendedRadius,
                  final Optional<VillagerWallPlan> wall, final Around around, final VillagerPitSurfaceSurveys surveys,
                  final String village, final long tick, final Optional<String> material) {
        final List<int[]> corners = this.candidates(world, centerX, centerZ, defendedRadius, wall, around).stream()
            .filter(corner -> !around.refused().contains(key(world, corner[0], corner[1]))).toList();
        final List<Level> levels = new ArrayList<>();
        for (int[] corner : corners) {
            final Level saved = surveys == null ? null : surveys.current(village, world, corner[0], corner[1], tick);
            levels.add(saved == null ? this.level(world, corner[0], corner[1]) : saved);
        }
        if (surveys != null) surveys.remember(village, world, corners, tick + VillagerDirtPit.SITING_PERIOD_TICKS);
        // Dirt where there is any; sand only where every candidate was read and none is dirt ground.
        final boolean dirtGround = levels.stream().anyMatch(level -> level.tops() == Tops.DIRT);
        final boolean allRead = levels.stream().noneMatch(level -> level.tops() == Tops.UNREAD);
        final Tops wanted = material.isPresent() ? ("minecraft:gravel".equals(material.orElseThrow()) ? Tops.GRAVEL : Tops.SAND)
            : dirtGround || !allRead ? Tops.DIRT : Tops.SAND;
        int unread = 0;
        int otherTop = 0;
        int uneven = 0;
        int crowded = 0;
        for (int index = 0; index < corners.size(); index++) {
            final int[] corner = corners.get(index);
            final Level level = levels.get(index);
            if (level.tops() == Tops.UNREAD) {
                unread++;
                continue;
            }
            if (level.tops() != wanted) {
                otherTop++;
                continue;
            }
            if (level.surface().isEmpty()) {
                uneven++;
                continue;
            }
            if (!clear(world, corner[0], corner[1], wall, around)) {
                crowded++;
                continue;
            }
            final int surface = level.surface().orElseThrow();
            final Optional<String> unnatural = this.unnatural(world, corner[0], surface, corner[1]);
            if (unnatural.isEmpty()) {
                return new Choice(Optional.of(new int[] {corner[0], surface, corner[1]}), Optional.empty(), Optional.empty(), level.top(), 0);
            }
            // One wide read a call: a candidate beside something made is remembered, an unread one is tried again.
            return "unread".equals(unnatural.orElseThrow()) ? Choice.none()
                : new Choice(Optional.empty(), Optional.of(key(world, corner[0], corner[1])), unnatural, level.top(), 0);
        }
        // Said by the caller once while it stays the same (the test server, 2026-11-14: a ten-minute stand at Sandwall gave one
        // refusal and then nothing, so nobody could tell why no site was taken).
        return Choice.nothingFits(corners.size() + " candidates not refused: " + unread + " not read yet, " + otherTop
            + " not topped by " + (wanted == Tops.DIRT ? "dirt or grass" : wanted == Tops.GRAVEL ? "gravel" : "sand") + " alone, " + uneven
            + " not level within a block, " + crowded + " too near a wall, house, plot, pit or another village", unread);
    }

    /** Candidate corners: beside the village's pits first, then the ring, the directions furthest from a gate first. */
    private List<int[]> candidates(
        final World world, final int centerX, final int centerZ, final double defendedRadius, final Optional<VillagerWallPlan> wall,
        final Around around
    ) {
        final List<int[]> corners = new ArrayList<>();
        final int beside = VillagerDirtPitLayout.SIDE + 2;
        for (VillagerDirtPitStore.Pit pit : around.pits()) {
            if (pit.worldId().equals(world.getUID())) {
                corners.add(new int[] {pit.x() + beside, pit.z()});
                corners.add(new int[] {pit.x() - beside, pit.z()});
                corners.add(new int[] {pit.x(), pit.z() + beside});
                corners.add(new int[] {pit.x(), pit.z() - beside});
            }
        }
        final List<int[]> gates = wall.map(plan -> plan.columns().stream()
            .filter(column -> column.kind() == VillagerWallPlan.Kind.GATE).map(column -> new int[] {column.x(), column.z()}).toList())
            .orElse(List.of());
        final List<int[]> ring = new ArrayList<>();
        for (int direction = 0; direction < DIRECTIONS.length; direction++) {
            final int[] ahead = DIRECTIONS[direction];
            final double length = Math.hypot(ahead[0], ahead[1]);
            // A diagonal takes the further of the two walls it runs between.
            double out = 0.0D;
            for (int cardinal = 0; cardinal < 4; cardinal++) {
                final int[] axis = DIRECTIONS[cardinal * 2];
                if (axis[0] * ahead[0] + axis[1] * ahead[1] > 0) {
                    out = Math.max(out, VillagerQuarrySites.wallDistance(wall, centerX, centerZ, defendedRadius, cardinal));
                }
            }
            final double from = Math.max(out + WALL_CLEARANCE_BLOCKS, defendedRadius) + VillagerDirtPitLayout.SIDE;
            for (int extra : EXTRA_DISTANCES) {
                final int x = centerX + (int) Math.round(ahead[0] / length * (from + extra)) - VillagerDirtPitLayout.SIDE / 2;
                final int z = centerZ + (int) Math.round(ahead[1] / length * (from + extra)) - VillagerDirtPitLayout.SIDE / 2;
                ring.add(new int[] {x, z, extra});
            }
        }
        // Nearer distances first; among them the corners furthest from every gate.
        ring.sort(Comparator.<int[]>comparingInt(corner -> corner[2]).thenComparingDouble(corner -> -gates.stream()
            .mapToDouble(gate -> Math.hypot(gate[0] - corner[0], gate[1] - corner[1])).min().orElse(0.0D)));
        ring.forEach(corner -> corners.add(new int[] {corner[0], corner[1]}));
        return corners;
    }

    /**
     * Reads a square: whether every column is topped by dirt or grass, every one by sand or red sand, or every one by gravel, and its
     * surface height when it is level within a block. A sand square's top is the kind most of its columns hold.
     */
    private Level level(final World world, final int x, final int z) {
        return level(column -> this.ground.readSurface(world, x + column / VillagerDirtPitLayout.SIDE,
            z + column % VillagerDirtPitLayout.SIDE));
    }

    /** Uses the same original X/Z order for a fresh world survey or a complete certified saved square. */
    static Level level(final java.util.function.IntFunction<VillagerQuarrySites.Ground.Surface> surfaces) {
        int highest = Integer.MIN_VALUE;
        int lowest = Integer.MAX_VALUE;
        int dirt = 0;
        int sand = 0;
        int redSand = 0;
        int gravel = 0;
        boolean unread = false;
        boolean unsaved = false;
        // Every column is asked, so that a reader from saves queues all of the square's unread ones at once.
        final int columns = VillagerDirtPitLayout.SIDE * VillagerDirtPitLayout.SIDE;
        for (int index = 0; index < columns; index++) {
            final var surface = surfaces.apply(index);
            if (surface instanceof SurfaceBlock top) {
                dirt += VillagerDirtPitLayout.dirt(top.key()) ? 1 : 0;
                sand += "minecraft:sand".equals(top.key()) ? 1 : 0;
                redSand += "minecraft:red_sand".equals(top.key()) ? 1 : 0;
                gravel += "minecraft:gravel".equals(top.key()) ? 1 : 0;
                highest = Math.max(highest, top.y());
                lowest = Math.min(lowest, top.y());
            } else {
                unsaved |= surface == MissingSurface.UNSAVED;
                unread |= surface == MissingSurface.UNREAD;
            }
        }
        if (unread) {
            return new Level(Tops.UNREAD, Optional.empty(), VillagerDirtPitLayout.DROP);
        }
        if (unsaved) {
            return new Level(Tops.OTHER, Optional.empty(), VillagerDirtPitLayout.DROP);
        }
        final Optional<Integer> level = highest - lowest <= 1 ? Optional.of(highest) : Optional.empty();
        if (dirt == columns) {
            return new Level(Tops.DIRT, level, VillagerDirtPitLayout.DROP);
        }
        if (sand + redSand == columns) {
            return new Level(Tops.SAND, level, sand >= redSand ? "minecraft:sand" : "minecraft:red_sand");
        }
        if (gravel == columns) {
            return new Level(Tops.GRAVEL, level, "minecraft:gravel");
        }
        return new Level(Tops.OTHER, Optional.empty(), VillagerDirtPitLayout.DROP);
    }

    /** Outside every defended area, clear of the wall and its gates, and clear of every named box. */
    private static boolean clear(
        final World world, final int x, final int z, final Optional<VillagerWallPlan> wall, final Around around
    ) {
        final int maxX = x + VillagerDirtPitLayout.SIDE - 1;
        final int maxZ = z + VillagerDirtPitLayout.SIDE - 1;
        for (VillagerDefendedArea area : around.defended()) {
            if (!Objects.equals(area.center().getWorld(), world)) {
                continue;
            }
            final double nearestX = Math.max(x, Math.min(area.center().getX(), maxX + 1.0D));
            final double nearestZ = Math.max(z, Math.min(area.center().getZ(), maxZ + 1.0D));
            if (Math.hypot(nearestX - area.center().getX(), nearestZ - area.center().getZ()) <= area.radiusBlocks()) {
                return false;
            }
        }
        if (wall.isPresent() && wall.orElseThrow().columns().stream()
            .anyMatch(column -> gap(x, z, maxX, maxZ, column.x(), column.z(), column.x(), column.z()) < WALL_CLEARANCE_BLOCKS)) {
            return false;
        }
        return around.boxes().stream().noneMatch(box -> gap(x, z, maxX, maxZ, box[0], box[1], box[2], box[3]) < KEEP_CLEAR_BLOCKS)
            && around.pits().stream().noneMatch(pit -> pit.worldId().equals(world.getUID()) && gap(x, z, maxX, maxZ, pit.x(), pit.z(),
                pit.x() + VillagerDirtPitLayout.SIDE - 1, pit.z() + VillagerDirtPitLayout.SIDE - 1) < 2);
    }

    /** The blocks between two boxes, 0 when they touch or overlap. */
    static int gap(
        final int minX, final int minZ, final int maxX, final int maxZ, final int otherMinX, final int otherMinZ, final int otherMaxX,
        final int otherMaxZ
    ) {
        final int dx = Math.max(0, Math.max(otherMinX - maxX, minX - otherMaxX) - 1);
        final int dz = Math.max(0, Math.max(otherMinZ - maxZ, minZ - otherMaxZ) - 1);
        return Math.max(dx, dz);
    }

    /**
     * The first block read near the square that open country does not hold, else {@code unread} when any block could not
     * be read yet, else empty. Every block is asked, so that a reader from saves queues all of the unread ones at once.
     */
    private Optional<String> unnatural(final World world, final int x, final int surfaceY, final int z) {
        boolean unread = false;
        for (int bx = x - SCAN_MARGIN_BLOCKS; bx < x + VillagerDirtPitLayout.SIDE + SCAN_MARGIN_BLOCKS; bx++) {
            for (int bz = z - SCAN_MARGIN_BLOCKS; bz < z + VillagerDirtPitLayout.SIDE + SCAN_MARGIN_BLOCKS; bz++) {
                for (int by = surfaceY - SCAN_BELOW; by <= surfaceY + SCAN_ABOVE; by++) {
                    final Optional<String> block = this.ground.key(world, bx, by, bz);
                    if (block.isEmpty()) {
                        unread = true;
                    } else if (!VillagerDirtPitLayout.natural(block.orElseThrow())) {
                        return Optional.of(block.orElseThrow() + " at " + bx + "," + by + "," + bz);
                    }
                }
            }
        }
        return unread ? Optional.of("unread") : Optional.empty();
    }
}
