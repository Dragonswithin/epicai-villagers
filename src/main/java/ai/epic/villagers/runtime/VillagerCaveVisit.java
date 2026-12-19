package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.bukkit.World;

/**
 * A miner's visit to a cave its mountain tunnel met, by the maintainer's rule (2026-12-01, in the question dialog): "The miner should
 * place blocks for a safe drop into the cave, run back out and block the tunnel at the start of the cave if attacked, and
 * explore and light up the cave if not attacked. Caves can be a very fast way to find the ore they need so should not be
 * ignored."
 *
 * <p>It holds each village's visit and decides its next step for {@link VillagerMountainTunnel}, which runs the Core steps
 * and {@link VillagerMountainIron}, which walks the miner. A visit goes: {@link Step.Descend} to the cave floor under the
 * opening ({@link #landing}), a walk Core may build down with placed blocks (Core API 3.53, {@code
 * VillagerNavigationRequests#caveDescent}); then, in the cave, {@link Step.Light} once at the landing and
 * {@link Step.Explore} of the ore seen from there; done, the tunnel ends. A Core reflex episode on the miner while it is in
 * the cave ({@link #attacked}) turns the visit to {@link Step.Retreat} into the tunnel and then {@link Step.Seal} of the
 * cave's start: the opening, and the head cell over it where the opening is a tunnel cell. A descent that fails
 * {@link #DESCENT_TRIES} times gives the visit up for the old way, ore reached by Core's approach from the tunnel. A cave
 * beside the tunnel is entered from the open cell beside the opening that is no tunnel cell, its floor looked for from
 * there down; a hole in the tunnel's floor from the hole down ({@link #landing}).</p>
 *
 * <p>Memory only: after a restart the tunnel meets the cave again and the visit starts over. Reads only through
 * {@link VillagerQuarrySites.Ground}; server-thread only.</p>
 */
final class VillagerCaveVisit {
    /** Descents that may fail before the visit is given up. */
    static final int DESCENT_TRIES = 3;
    /** How far below the opening the cave floor is looked for. */
    static final int FLOOR_SCAN_BLOCKS = 24;

    /** The visit's next step. */
    sealed interface Step permits Step.Descend, Step.Light, Step.Explore, Step.Retreat, Step.Seal, Step.GivenUp {
        /** Walk down to this landing, building the drop with placed blocks where it must. */
        record Descend(VillagerQuarryLayout.Cell landing) implements Step { }
        /** Light the cave at the landing, once. */
        record Light(VillagerQuarryLayout.Cell landing) implements Step { }
        /** Dig the ore seen from the landing, then end. */
        record Explore(VillagerQuarryLayout.Cell landing) implements Step { }
        /** Attacked: walk back into the tunnel. */
        record Retreat() implements Step { }
        /** Back in the tunnel: block these open cells at the cave's start, then end. */
        record Seal(List<VillagerQuarryLayout.Cell> cells) implements Step { }
        /** No descent: the cave is left to Core's approach from the tunnel. */
        record GivenUp() implements Step { }
    }

    private static final class Visit {
        VillagerQuarryLayout.Cell landing;
        boolean in;
        boolean lit;
        boolean attacked;
        boolean back;
        int failures;
    }

    private final Map<String, Visit> visits = new HashMap<>();

    /**
     * The next step of a village's visit.
     *
     * @param key village cluster key
     * @param ground the blocks
     * @param world the cave's world
     * @param opening where the tunnel met the cave: a hole in its floor, or an open tunnel cell beside the cave
     * @param tunnel whether a cell is one of the tunnel's own; the opening is one where the cave lies beside the tunnel
     * @return the step
     */
    Step next(final String key, final VillagerQuarrySites.Ground ground, final World world, final VillagerQuarryLayout.Cell opening,
        final Predicate<VillagerQuarryLayout.Cell> tunnel) {
        final boolean tunnelCell = tunnel.test(opening);
        final Visit visit = this.visits.computeIfAbsent(key, ignored -> new Visit());
        if (visit.attacked) {
            if (!visit.back) {
                return new Step.Retreat();
            }
            final List<VillagerQuarryLayout.Cell> start = tunnelCell
                ? List.of(opening, new VillagerQuarryLayout.Cell(opening.x(), opening.y() + 1, opening.z(), opening.part()))
                : List.of(opening);
            return new Step.Seal(start.stream().filter(cell -> VillagerTunnelRule.open(ground, world, cell.x(), cell.y(), cell.z())).toList());
        }
        if (visit.failures >= DESCENT_TRIES) {
            return new Step.GivenUp();
        }
        if (visit.landing == null) {
            final Optional<VillagerQuarryLayout.Cell> found = tunnelCell ? beside(ground, world, opening, tunnel)
                : landing(ground, world, opening);
            if (found.isEmpty()) {
                visit.failures = DESCENT_TRIES;
                return new Step.GivenUp();
            }
            visit.landing = found.orElseThrow();
        }
        if (!visit.in) {
            return new Step.Descend(visit.landing);
        }
        if (!visit.lit) {
            visit.lit = true;
            return new Step.Light(visit.landing);
        }
        return new Step.Explore(visit.landing);
    }

    /**
     * The cave floor under an opening: the first cell below it, within {@link #FLOOR_SCAN_BLOCKS}, that is open with an open
     * cell over it and closed ground under it, and holds no water or lava.
     *
     * @return the landing's feet cell, or empty where none is found or the scan meets a fluid
     */
    static Optional<VillagerQuarryLayout.Cell> landing(final VillagerQuarrySites.Ground ground, final World world,
        final VillagerQuarryLayout.Cell opening) {
        for (int y = opening.y(); y > opening.y() - FLOOR_SCAN_BLOCKS; y--) {
            final VillagerQuarryLayout.Cell cell = new VillagerQuarryLayout.Cell(opening.x(), y, opening.z(), opening.part());
            if (ground.key(world, cell.x(), y, cell.z()).map(VillagerMineBlocks::fluid).orElse(false)
                || ground.key(world, cell.x(), y - 1, cell.z()).map(VillagerMineBlocks::fluid).orElse(false)) {
                return Optional.empty();
            }
            if (!VillagerTunnelRule.open(ground, world, cell.x(), y - 1, cell.z())) {
                return VillagerTunnelRule.open(ground, world, cell.x(), y, cell.z())
                    && VillagerTunnelRule.open(ground, world, cell.x(), y + 1, cell.z()) && y < opening.y()
                    ? Optional.of(cell) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * The cave floor beside a tunnel cell that opens into a cave: for each side of the opening that is open and no tunnel
     * cell, the first cell from there down that is open with an open cell over it and closed ground under it, as
     * {@link #landing} reads it, but the side cell itself may be the landing (live on the test server 2026-12-03 Caleb's cave at
     * -586,101,644 lay beside the tunnel, and the scan straight down from the tunnel cell met the tunnel's own floor, so the
     * visit was given up unsaid).
     *
     * @return the landing's feet cell, or empty where no side gives one
     */
    static Optional<VillagerQuarryLayout.Cell> beside(final VillagerQuarrySites.Ground ground, final World world,
        final VillagerQuarryLayout.Cell opening, final Predicate<VillagerQuarryLayout.Cell> tunnel) {
        for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            final VillagerQuarryLayout.Cell cell = new VillagerQuarryLayout.Cell(opening.x() + side[0], opening.y(), opening.z() + side[1],
                opening.part());
            if (tunnel.test(cell) || !VillagerTunnelRule.open(ground, world, cell.x(), cell.y(), cell.z())) {
                continue;
            }
            final Optional<VillagerQuarryLayout.Cell> found = landing(ground, world,
                new VillagerQuarryLayout.Cell(cell.x(), cell.y() + 1, cell.z(), cell.part()));
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /** @return whether the village's miner is down in the cave */
    boolean in(final String key) {
        final Visit visit = this.visits.get(key);
        return visit != null && visit.in && !visit.back;
    }

    /** The descent arrived: the miner is in the cave. */
    void descended(final String key) {
        this.visits.computeIfAbsent(key, ignored -> new Visit()).in = true;
    }

    /** A descent did not arrive. */
    void descentFailed(final String key) {
        this.visits.computeIfAbsent(key, ignored -> new Visit()).failures++;
    }

    /** The miner, in the cave, was attacked: it runs back and seals. */
    void attacked(final String key) {
        final Visit visit = this.visits.get(key);
        if (visit != null && visit.in) {
            visit.attacked = true;
        }
    }

    /** @return whether the village's visit turned to a retreat */
    boolean retreating(final String key) {
        final Visit visit = this.visits.get(key);
        return visit != null && visit.attacked;
    }

    /** The miner is back in the tunnel. */
    void back(final String key) {
        final Visit visit = this.visits.get(key);
        if (visit != null) {
            visit.back = true;
        }
    }

    /** Forgets a village's visit, as when its tunnel ends or a new site is found. */
    void forget(final String key) {
        this.visits.remove(key);
    }
}
