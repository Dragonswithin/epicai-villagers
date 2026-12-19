package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.mining.VillagerMountainTripStore;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Finds where a village's miner digs for iron in high ground ("High ground, any biome", "Up to 512
 * blocks", "Tunnel into the side"; iron ore is placed 90 times a chunk from y 80 to 384, most near y 232, against 10
 * around y 16): the nearest ground whose surface rises above {@link #HIGH_GROUND_Y} within {@link #RADIUS} blocks of the
 * village's centre, and on its slope a mouth for a straight tunnel into rock.
 *
 * <p>A look is two kinds of Core ground read ({@link WorldSurveyService#readGround}: loaded chunks read live, saved ones
 * from their region files, nothing loaded or generated; a chunk never generated reads {@code UNREAD} and is simply not
 * known). First one coarse read of the columns every {@link #GRID} blocks within the radius ({@link #coarse}), whose
 * read columns above the height, with no water or lava on them, give up to {@link #CANDIDATES} candidates, nearest the
 * centre first, each at least a fine window apart. Then, for each candidate in turn, one fine read of every column of the
 * {@link #FINE_SIDE}-block square round it, in which {@link #mouth} picks the stand nearest the centre: a read column
 * with no water, lava or trunk on it, its ground at least {@link #MOUTH_LEAST_Y}, beside a column whose ground rises at
 * least three above it ({@link #ROCK_COLUMNS} columns on in the same line, and the columns on both sides of the first
 * rising over the tunnel's head cell), so that a tunnel one wide and two high at the stand's feet runs into the slope
 * under rock, and no nearer than
 * {@link #SPENT_CLEARANCE} blocks to a stand whose tunnel has ended. The first candidate with such a stand gives the site;
 * none gives a reason. One look runs at a time over every village, so this owner holds at most one of the plugin's two
 * ground reads; a read Core refuses (two already running) is asked again on a later poll, and one that fails ends the look
 * with a reason. Memory only; the caller saves the site. Server-thread only.</p>
 */
final class VillagerMountainSites {
    /** How far from a village's centre high ground is looked for, in blocks ("Up to 512 blocks"). */
    static final int RADIUS = 512;
    /** The spacing of the coarse read's columns, in blocks: 3,209 columns over the radius, within one read's 4,096. */
    static final int GRID = 16;
    /** The ground height a candidate's surface rises above (the maintainer's "above about y 110"). */
    static final int HIGH_GROUND_Y = 110;
    /** The lowest ground a mouth's stand may have, inside iron's richer band from y 80 up. */
    static final int MOUTH_LEAST_Y = 96;
    /** The side of the square read round a candidate: 4,096 columns, one read. */
    static final int FINE_SIDE = 64;
    /** How many candidates one look reads finely before it says there is no mouth. */
    static final int CANDIDATES = 3;
    /** How many columns on from the stand must rise over the tunnel's head. */
    static final int ROCK_COLUMNS = 3;
    /** How near a stand whose tunnel has ended no new stand is taken, in blocks. */
    static final int SPENT_CLEARANCE = 8;
    private static final int[][] DIRECTIONS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

    /**
     * A finished look.
     *
     * @param villageKey the village it was for
     * @param site the site found, or empty
     * @param why what the look found, as a clause for the log line
     */
    record Result(String villageKey, Optional<VillagerMountainTripStore.Site> site, String why) {
    }

    /** The look under way. */
    private static final class Look {
        private final String key;
        private final UUID world;
        private final int centerX;
        private final int centerZ;
        private final List<VillagerMountainTripStore.Site> spent;
        private GroundReadId pending;
        private List<int[]> candidates;
        private int candidate;
        private int highest = Integer.MIN_VALUE;

        private Look(final String key, final UUID world, final int centerX, final int centerZ,
            final List<VillagerMountainTripStore.Site> spent) {
            this.key = key;
            this.world = world;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.spent = List.copyOf(spent);
        }
    }

    private final WorldSurveyService survey;
    private Look look;

    /** @param survey Core's world survey, for the ground reads */
    VillagerMountainSites(final WorldSurveyService survey) {
        this.survey = Objects.requireNonNull(survey, "survey");
    }

    /**
     * Begins a look for a village unless one is under way.
     *
     * @param villageKey the village
     * @param world the village's world
     * @param centerX the village's centre
     * @param centerZ the village's centre
     * @param spent the stands of the village's ended tunnels
     * @return whether the look began
     */
    boolean begin(final String villageKey, final UUID world, final int centerX, final int centerZ,
        final List<VillagerMountainTripStore.Site> spent) {
        if (this.look != null) {
            return false;
        }
        this.look = new Look(villageKey, world, centerX, centerZ, spent);
        return true;
    }

    /** @return the village whose look is under way, if any */
    Optional<String> looking() {
        return Optional.ofNullable(this.look).map(current -> current.key);
    }

    /**
     * Sends the look's next read, or reads what came back.
     *
     * @return the look's result once it has finished, else empty
     */
    Optional<Result> poll() {
        final Look current = this.look;
        if (current == null) {
            return Optional.empty();
        }
        if (current.pending == null) {
            final List<GroundColumn> columns = current.candidates == null ? coarse(current.centerX, current.centerZ)
                : fine(current.candidates.get(current.candidate));
            final ApiResult<GroundReadId> submitted = this.survey.readGround(
                new GroundReadRequest(VillagerOwnership.PLUGIN_KEY, current.world, columns));
            submitted.value().ifPresent(id -> current.pending = id);
            return Optional.empty();
        }
        final ApiResult<GroundRead> read = this.survey.groundRead(current.pending);
        if (read.value().isPresent() && read.value().orElseThrow().state() == GroundReadState.READING) {
            return Optional.empty();
        }
        current.pending = null;
        if (read.value().isEmpty() || read.value().orElseThrow().state() != GroundReadState.COMPLETE) {
            return this.finish(Optional.empty(), "Core's ground read did not finish ("
                + read.value().map(GroundRead::detail).orElse(read.code()) + ")");
        }
        final List<GroundColumnFact> facts = read.value().orElseThrow().columns();
        if (current.candidates == null) {
            return this.candidates(current, facts);
        }
        final Optional<VillagerMountainTripStore.Site> site = mouth(facts, current.centerX, current.centerZ, current.spent);
        if (site.isPresent()) {
            final var found = site.orElseThrow();
            return this.finish(site, "high ground rises to y " + current.highest + "; the stand at " + found.standX() + ","
                + found.feetY() + "," + found.standZ() + " is " + (int) Math.round(Math.hypot(found.standX() - current.centerX,
                found.standZ() - current.centerZ)) + " blocks from its centre");
        }
        current.candidate++;
        if (current.candidate < current.candidates.size()) {
            return Optional.empty();
        }
        return this.finish(Optional.empty(), "the high ground nearest it, up to y " + current.highest
            + ", has no slope to tunnel into at y " + MOUTH_LEAST_Y + " or above in the " + current.candidates.size()
            + " places read");
    }

    /** Drops the look under way; a read Core is still making is left to finish unread. */
    void stop() {
        this.look = null;
    }

    private Optional<Result> candidates(final Look current, final List<GroundColumnFact> facts) {
        final long read = facts.stream().filter(fact -> fact.source() != GroundReadSource.UNREAD).count();
        if (read == 0) {
            return this.finish(Optional.empty(), "none of the ground within " + RADIUS + " blocks has been generated and saved");
        }
        final List<GroundColumnFact> high = facts.stream()
            .filter(fact -> fact.source() != GroundReadSource.UNREAD && fact.fluid() == GroundFluid.NONE)
            .filter(fact -> fact.groundY().isPresent() && fact.groundY().getAsInt() > HIGH_GROUND_Y)
            .sorted(Comparator.comparingDouble((GroundColumnFact fact) -> distanceSquared(fact.x(), fact.z(), current.centerX,
                current.centerZ)).thenComparingInt(GroundColumnFact::x).thenComparingInt(GroundColumnFact::z))
            .toList();
        if (high.isEmpty()) {
            return this.finish(Optional.empty(), "none of the " + read + " columns read within " + RADIUS
                + " blocks rises above y " + HIGH_GROUND_Y);
        }
        final List<int[]> chosen = new ArrayList<>();
        for (GroundColumnFact fact : high) {
            if (chosen.size() < CANDIDATES && chosen.stream().noneMatch(other ->
                Math.abs(other[0] - fact.x()) < FINE_SIDE && Math.abs(other[1] - fact.z()) < FINE_SIDE)) {
                chosen.add(new int[] {fact.x(), fact.z()});
            }
            current.highest = Math.max(current.highest, fact.groundY().getAsInt());
        }
        current.candidates = List.copyOf(chosen);
        current.candidate = 0;
        return Optional.empty();
    }

    private Optional<Result> finish(final Optional<VillagerMountainTripStore.Site> site, final String why) {
        final Result result = new Result(this.look.key, site, why);
        this.look = null;
        return Optional.of(result);
    }

    /**
     * The coarse read's columns: every {@link #GRID} blocks within {@link #RADIUS} of the centre.
     *
     * @param centerX the village's centre
     * @param centerZ the village's centre
     * @return the columns, at most one read's
     */
    static List<GroundColumn> coarse(final int centerX, final int centerZ) {
        final List<GroundColumn> columns = new ArrayList<>();
        final int steps = RADIUS / GRID;
        for (int dx = -steps; dx <= steps; dx++) {
            for (int dz = -steps; dz <= steps; dz++) {
                if (dx * dx + dz * dz <= steps * steps && columns.size() < GroundReadRequest.MAXIMUM_COLUMNS) {
                    columns.add(new GroundColumn(centerX + dx * GRID, centerZ + dz * GRID));
                }
            }
        }
        return List.copyOf(columns);
    }

    /** Every column of the {@link #FINE_SIDE}-block square round a candidate. */
    private static List<GroundColumn> fine(final int[] candidate) {
        final List<GroundColumn> columns = new ArrayList<>();
        for (int dx = -FINE_SIDE / 2; dx < FINE_SIDE / 2; dx++) {
            for (int dz = -FINE_SIDE / 2; dz < FINE_SIDE / 2; dz++) {
                columns.add(new GroundColumn(candidate[0] + dx, candidate[1] + dz));
            }
        }
        return List.copyOf(columns);
    }

    /**
     * Picks a tunnel's stand from a fine read: nearest the centre, as the class says.
     *
     * @param facts the read columns
     * @param centerX the village's centre
     * @param centerZ the village's centre
     * @param spent the stands of the village's ended tunnels
     * @return the site, or empty when the read holds no such slope
     */
    static Optional<VillagerMountainTripStore.Site> mouth(final List<GroundColumnFact> facts, final int centerX, final int centerZ,
        final List<VillagerMountainTripStore.Site> spent) {
        final Map<Long, Integer> ground = new HashMap<>();
        final Set<Long> standable = new HashSet<>();
        for (GroundColumnFact fact : facts) {
            if (fact.source() == GroundReadSource.UNREAD || fact.groundY().isEmpty() || fact.fluid() != GroundFluid.NONE) {
                continue;
            }
            ground.put(column(fact.x(), fact.z()), fact.groundY().getAsInt());
            if (fact.trunk().isEmpty()) {
                standable.add(column(fact.x(), fact.z()));
            }
        }
        VillagerMountainTripStore.Site best = null;
        double bestDistance = Double.MAX_VALUE;
        for (GroundColumnFact fact : facts) {
            final long stand = column(fact.x(), fact.z());
            if (!standable.contains(stand) || ground.get(stand) < MOUTH_LEAST_Y) {
                continue;
            }
            final int feet = ground.get(stand) + 1;
            for (int direction = 0; direction < 4; direction++) {
                final VillagerMountainTripStore.Site site = new VillagerMountainTripStore.Site(fact.x(), feet, fact.z(), direction);
                final double distance = distanceSquared(fact.x(), fact.z(), centerX, centerZ);
                if (distance < bestDistance && intoRock(ground, site) && spent.stream().noneMatch(old ->
                    Math.abs(old.standX() - site.standX()) <= SPENT_CLEARANCE && Math.abs(old.standZ() - site.standZ()) <= SPENT_CLEARANCE
                        && Math.abs(old.feetY() - site.feetY()) <= SPENT_CLEARANCE)) {
                    best = site;
                    bestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether the columns ahead of a stand rise over the tunnel's head, and the first one's sides over its head cell. */
    private static boolean intoRock(final Map<Long, Integer> ground, final VillagerMountainTripStore.Site site) {
        final int[] ahead = DIRECTIONS[site.direction()];
        final int[] side = DIRECTIONS[Math.floorMod(site.direction() + 1, 4)];
        for (int column = 1; column <= ROCK_COLUMNS; column++) {
            final Integer top = ground.get(column(site.standX() + ahead[0] * column, site.standZ() + ahead[1] * column));
            if (top == null || top < site.feetY() + 2) {
                return false;
            }
        }
        for (int sign : new int[] {1, -1}) {
            final Integer top = ground.get(column(site.standX() + ahead[0] + side[0] * sign, site.standZ() + ahead[1] + side[1] * sign));
            if (top == null || top < site.feetY() + 1) {
                return false;
            }
        }
        return true;
    }

    private static long column(final int x, final int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static double distanceSquared(final int x, final int z, final int centerX, final int centerZ) {
        final double dx = x - centerX;
        final double dz = z - centerZ;
        return dx * dx + dz * dz;
    }
}
