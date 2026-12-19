package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerIronBranchStore;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerQuarryStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Chooses the cells of a village quarry's iron branch: when the village wants iron, its miner digs a straight tunnel
 * on from the stair's bottom step, near y 16 where iron ore lies thickest, and keeps the iron ore it reaches (the maintainer,
 * 2026-11-30, question dialog, "Miners seek ore": "This costs more digging and a deeper, riskier mine"). Live
 * 2026-11-30 on the test server the quarries of both villages met no iron ore in two hours, and 29 smelting orders for iron
 * ingots went unmade.
 *
 * <p>{@link VillagerQuarryProgress#next} asks {@link #next} once the stair's layout is dug to its bottom and before it
 * would end the stair there. A branch begins while the village wants iron ({@link VillagerIronWant}, read lazily),
 * whatever its miner's pickaxe, so that a moment without want pauses it rather than ending the stair; it is dug only
 * by a miner that carries a pickaxe that harvests iron ore (stone or better), and waits for one with
 * {@link #PICKAXE_WAIT}, which {@code VillagerQuarry} turns into the miner's need for one. Its cells are
 * {@link VillagerQuarryLayout#ironTunnel}'s, one wide and two high, with a torch cell every few blocks lit by a miner
 * that carries a torch and passed by one that does not. The tunnel keeps the shared tunnel rule
 * ({@link VillagerTunnelRule}, which the mountain tunnel follows too): a column whose floor is open, a cell beside water
 * or lava, a block a miner may not take or needs a better pickaxe for, and an open cell with open ground beside it other
 * than the stair's bottom step (a cave) end the branch for good, as does a cell still standing after {@link #TRIES} digs
 * and the tunnel's last cell. The ore met beside the tunnel is followed by the quarry's ordinary vein rule
 * ({@link VillagerQuarryProgress#queueOres}), which leaves the tunnel's own cells ({@link #owns}) and floor
 * ({@link #floor}) to this owner. When the village no longer wants iron the branch pauses and holds its stair, so the
 * branch is there when iron is wanted again, for at most {@link #PAUSE_DAYS} game days, after which it ends; an ended
 * branch lets the stair end at its bottom as before, and a new stair or a new site ends any branch of the old one
 * ({@link #stairGone}). One line each is logged when a branch begins, pauses, resumes or ends, with the reason.</p>
 *
 * <p>Mountain first, y 16 fallback: while the village knows high ground within 512 blocks its miner
 * walks out to dig iron in a mountain's side ({@link VillagerMountainIron}), and the quarry has it, and so digs this
 * branch, only on a day it does not go out; with no high ground known the branch digs as before.</p>
 *
 * <p>The branch, its cursor and its pause day are saved through {@link VillagerIronBranchStore} on every change; the
 * failed digs of a cell are counted in memory only, so a restart tries a standing cell afresh. A walk to a tunnel cell
 * goes down the stair to its bottom step ({@link #entry}) and, from there or inside the tunnel ({@link #near}),
 * straight to the cell. Server-thread only.</p>
 */
final class VillagerIronBranch {
    /** Game days a paused branch holds its stair before it ends. */
    static final long PAUSE_DAYS = 3L;
    /** Digs of one tunnel cell that may leave it standing before the branch ends. */
    static final int TRIES = VillagerTunnelRule.TRIES;
    /** The pickaxe tier that harvests iron ore: stone or better. */
    static final int IRON_TIER = VillagerMineBlocks.tier("minecraft:iron_ore");
    /**
     * The wait while the branch wants digging and the miner's pickaxe is below {@link #IRON_TIER}; {@code VillagerQuarry}
     * reads it to list the miner's need for a stone or better pickaxe.
     */
    static final String PICKAXE_WAIT = "the village wants iron, and the iron branch needs a pickaxe of stone or better";

    private final VillagerIronBranchStore store;
    private final VillagerQuarrySites.Ground ground;
    private final Function<String, VillagerQuarryStore.Quarry> quarries;
    private final Logger logger;
    private final Map<String, VillagerIronBranchStore.Branch> branches = new HashMap<>();
    /** Each village's tunnel cells, with the quarry and stair they were laid out for. */
    private final Map<String, Tunnel> tunnels = new HashMap<>();
    /** The digs of each village's present tunnel cell that left it standing; memory only. */
    private final Map<String, Integer> tries = new HashMap<>();

    /** A tunnel laid out for one quarry's stair: its pit, surface, direction and bottom. */
    private record Tunnel(int x, int z, int surfaceY, int direction, int bottomY, List<VillagerQuarryLayout.Cell> cells) {
        boolean of(final VillagerQuarryStore.Quarry quarry) {
            return quarry.x() == this.x && quarry.z() == this.z && quarry.surfaceY() == this.surfaceY
                && quarry.direction() == this.direction && quarry.bottomY() == this.bottomY;
        }
    }

    /**
     * Creates the owner and reads the saved branches.
     *
     * @param store the saved branches
     * @param ground reads the quarry's blocks
     * @param quarries each village's present quarry, by key, or null; the tunnel is laid out from it
     * @param logger plugin logger
     */
    VillagerIronBranch(final VillagerIronBranchStore store, final VillagerQuarrySites.Ground ground,
        final Function<String, VillagerQuarryStore.Quarry> quarries, final Logger logger) {
        this.store = Objects.requireNonNull(store, "store");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.quarries = Objects.requireNonNull(quarries, "quarries");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.branches.putAll(store.load());
        } catch (IOException failure) {
            logger.warning("Village quarries' iron branches not kept (" + failure.getMessage() + "); a branch begins again.");
        }
    }

    /**
     * Chooses the branch's next job at a quarry whose stair's layout is dug to its bottom and has not ended.
     *
     * @param key village cluster key
     * @param world the quarry's world
     * @param quarry the village's present quarry
     * @param tier the best pickaxe tier the miner carries
     * @param hasTorch whether the miner carries a light
     * @param wantsIron whether the village wants iron now, read only when it decides something
     * @param torch the torch placement for a tunnel torch cell
     * @return the job, or empty when there is no branch to dig and the stair ends at its bottom as before
     */
    Optional<VillagerQuarryProgress.Choice> next(
        final String key, final World world, final VillagerQuarryStore.Quarry quarry, final int tier, final boolean hasTorch,
        final BooleanSupplier wantsIron, final Function<VillagerQuarryLayout.Cell, VillagerQuarryProgress.Torch> torch
    ) {
        VillagerIronBranchStore.Branch branch = this.branches.get(key);
        if (branch != null && !branch.of(quarry)) {
            this.stairGone(key);
            branch = null;
        }
        if (branch != null && branch.ended()) {
            return Optional.empty();
        }
        final boolean wanted = wantsIron.getAsBoolean();
        if (branch == null) {
            if (!wanted) {
                return Optional.empty();
            }
            // Begun whatever the pickaxe, so a moment without want pauses it rather than ending the stair (live
            // 2026-11-30, the test server, Firholt: its miner waited with a wooden pickaxe, one read found no want, and the stair
            // ended at its bottom with no branch).
            branch = new VillagerIronBranchStore.Branch(quarry.x(), quarry.z(), quarry.direction(), 0, false, -1L);
            this.put(key, branch);
            final var entry = entry(quarry);
            this.logger.info("Village " + key + " quarry begins an iron branch leading " + "ESWN".charAt(quarry.direction())
                + " from its stair's bottom at " + entry.x() + "," + entry.y() + "," + entry.z()
                + ": the village needs iron and its chests hold none.");
        }
        final long day = VillagerQuarryProgress.day(world);
        if (!wanted) {
            if (!branch.paused()) {
                this.put(key, branch.pausedOn(day));
                this.logger.info("Village " + key + " quarry pauses its iron branch at cut " + branch.next()
                    + ": the village's need for iron is met.");
            } else if (day - branch.pausedDay() >= PAUSE_DAYS) {
                this.end(key, "the village has not wanted iron for " + PAUSE_DAYS + " days");
                return Optional.empty();
            }
            return Optional.of(new VillagerQuarryProgress.Wait("the iron branch is paused: the village wants no iron now"));
        }
        if (branch.paused()) {
            branch = branch.pausedOn(-1L);
            this.put(key, branch);
            this.logger.info("Village " + key + " quarry resumes its iron branch at cut " + branch.next()
                + ": the village needs iron again and its chests hold none.");
        }
        if (tier < IRON_TIER) {
            return Optional.of(new VillagerQuarryProgress.Wait(PICKAXE_WAIT));
        }
        return this.cut(key, world, tier, hasTorch, torch);
    }

    /** The tunnel's next cell from the saved cursor, by the shared tunnel rule; the cells it passed move the cursor on. */
    private Optional<VillagerQuarryProgress.Choice> cut(final String key, final World world, final int tier, final boolean hasTorch,
        final Function<VillagerQuarryLayout.Cell, VillagerQuarryProgress.Torch> torch) {
        final List<VillagerQuarryLayout.Cell> cells = this.tunnel(key);
        final VillagerIronBranchStore.Branch branch = this.branches.get(key);
        final VillagerQuarryLayout.Cell entry = entry(this.quarries.apply(key));
        final VillagerTunnelRule.Look look = VillagerTunnelRule.look(this.ground, world, cells, branch.next(),
            this.tries.getOrDefault(key, 0), tier, hasTorch,
            (x, y, z) -> x == entry.x() && z == entry.z() && y >= entry.y() && y <= entry.y() + 2);
        if (look.cursor() != branch.next()) {
            this.put(key, branch.at(look.cursor()));
            this.tries.remove(key);
        }
        return switch (look.next()) {
            case VillagerTunnelRule.Dig dig -> Optional.of(new VillagerQuarryProgress.Dig(dig.cell()));
            case VillagerTunnelRule.Light light -> Optional.of(torch.apply(light.cell()));
            case VillagerTunnelRule.Unread unread -> Optional.of(new VillagerQuarryProgress.Wait("the iron branch's next cell at "
                + unread.cell().x() + "," + unread.cell().y() + "," + unread.cell().z() + " is not read yet"));
            case VillagerTunnelRule.End end -> this.ended(key, end.why());
        };
    }

    /**
     * Notes that a step on a cell ended, dug, failed or refused. The branch's present torch cell is passed; its present
     * dug cell counts one dig, and the next look passes it once it is open or ends the branch after {@link #TRIES}.
     *
     * @param key village cluster key
     * @param cell the cell of the step
     * @return whether the cell was the branch's present cell
     */
    boolean passed(final String key, final VillagerQuarryLayout.Cell cell) {
        final Optional<VillagerQuarryLayout.Cell> present = this.present(key);
        if (present.isEmpty() || !present.orElseThrow().equals(cell)) {
            return false;
        }
        if (cell.part() == VillagerQuarryLayout.Part.TORCH) {
            this.advance(key);
        } else {
            this.tries.merge(key, 1, Integer::sum);
        }
        return true;
    }

    /** @return whether a cell is one of the tunnel cells of the village's present, unended branch */
    boolean owns(final String key, final VillagerQuarryLayout.Cell cell) {
        final var branch = this.branches.get(key);
        return branch != null && !branch.ended() && this.tunnel(key).stream()
            .anyMatch(own -> own.x() == cell.x() && own.y() == cell.y() && own.z() == cell.z());
    }

    /** @return whether a cell is the floor of the village's present, unended branch, which no vein takes */
    boolean floor(final String key, final VillagerQuarryLayout.Cell cell) {
        final var branch = this.branches.get(key);
        return branch != null && !branch.ended() && VillagerQuarryLayout.floors(this.tunnel(key)).stream()
            .anyMatch(own -> own.x() == cell.x() && own.y() == cell.y() && own.z() == cell.z());
    }

    /**
     * Where a walk to a cell in or beside the tunnel, a vein ore it uncovered among them, goes down the stair to: the
     * stair's bottom step. The stair's own steps end there, so a leg aimed past it would name no step.
     *
     * @param key village cluster key
     * @param quarry the village's present quarry
     * @param cell the cell to dig or light
     * @return the bottom step's feet cell, empty when the cell is not by the branch of the quarry's present stair
     */
    Optional<VillagerQuarryLayout.Cell> entry(final String key, final VillagerQuarryStore.Quarry quarry, final VillagerQuarryLayout.Cell cell) {
        return this.near(key, quarry, cell.x(), cell.y(), cell.z()) ? Optional.of(entry(quarry)) : Optional.empty();
    }

    /**
     * Whether a place lies in or beside the tunnel of the quarry's present stair, ended or not, or by the stair's bottom
     * step: a body there walks straight to a tunnel cell.
     *
     * @param key village cluster key
     * @param quarry the village's present quarry
     * @param x block x
     * @param y feet y
     * @param z block z
     * @return true there
     */
    boolean near(final String key, final VillagerQuarryStore.Quarry quarry, final int x, final int y, final int z) {
        final var entry = entry(quarry);
        final var branch = this.branches.get(key);
        if (y < entry.y() - 1 || y > entry.y() + 2 || branch == null || !branch.of(quarry)) {
            return false;
        }
        return Math.abs(x - entry.x()) <= 2 && Math.abs(z - entry.z()) <= 2 || this.tunnel(key).stream()
            .anyMatch(own -> Math.abs(x - own.x()) <= 2 && Math.abs(z - own.z()) <= 2);
    }

    /**
     * Ends the village's branch, if one is unended, because its stair has given way to a new stair or a new site, and
     * forgets the branch.
     *
     * @param key village cluster key
     */
    void stairGone(final String key) {
        final var branch = this.branches.get(key);
        if (branch != null && !branch.ended()) {
            this.put(key, branch.endedForGood());
            this.logger.info("Village " + key + " quarry's iron branch ends at cut " + branch.next() + ": its stair has ended.");
        }
        this.tunnels.remove(key);
        this.tries.remove(key);
    }

    private static VillagerQuarryLayout.Cell entry(final VillagerQuarryStore.Quarry quarry) {
        return VillagerQuarryLayout.tunnelEntry(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction(), quarry.bottomY());
    }

    private Optional<VillagerQuarryLayout.Cell> present(final String key) {
        final var branch = this.branches.get(key);
        final List<VillagerQuarryLayout.Cell> cells = branch == null || branch.ended() ? List.of() : this.tunnel(key);
        return branch != null && branch.next() < cells.size() ? Optional.of(cells.get(branch.next())) : Optional.empty();
    }

    /** The tunnel of the village's branch, laid out from its present quarry; empty when the branch is not that quarry's. */
    private List<VillagerQuarryLayout.Cell> tunnel(final String key) {
        final var branch = this.branches.get(key);
        final var quarry = this.quarries.apply(key);
        if (branch == null || quarry == null || !branch.of(quarry)) {
            return List.of();
        }
        final Tunnel known = this.tunnels.get(key);
        if (known != null && known.of(quarry)) {
            return known.cells();
        }
        final var laid = new Tunnel(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction(), quarry.bottomY(),
            VillagerQuarryLayout.ironTunnel(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction(), quarry.bottomY()));
        this.tunnels.put(key, laid);
        return laid.cells();
    }

    private void advance(final String key) {
        this.put(key, this.branches.get(key).advanced());
        this.tries.remove(key);
    }

    private Optional<VillagerQuarryProgress.Choice> ended(final String key, final String why) {
        this.end(key, why);
        return Optional.empty();
    }

    private void end(final String key, final String why) {
        final var branch = this.branches.get(key);
        this.put(key, branch.endedForGood());
        this.tries.remove(key);
        this.logger.info("Village " + key + " quarry's iron branch ends at cut " + branch.next() + ": " + why + ".");
    }

    private void put(final String key, final VillagerIronBranchStore.Branch branch) {
        this.branches.put(key, branch);
        try {
            this.store.save(key, branch);
        } catch (IOException failure) {
            this.logger.warning("Could not save village " + key + "'s iron branch: " + failure.getMessage());
        }
    }
}
