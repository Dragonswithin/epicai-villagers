package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Has a resident that stands, waiting or idle, in a block that hurts it step out of it to the nearest harmless place
 * (Minds, as director, 2026-11-15, from the new world: the taiga village's Wesley stood among sweet-berry bushes and took
 * their thorns through two of Core's harm escapes that gave up, until he happened to walk off).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each resident no other owner drives whose feet or head cell holds one of
 * {@link VillagerGleaning#HARMFUL} (a berry bush, fire, cactus, powder snow, a wither rose, lava, a campfire), or who
 * stands on magma, is walked through Core to the nearest cell within {@link #REACH_BLOCKS} across and one up or down
 * where a body stands on solid ground with nothing that hurts at its feet, its head or under it; the walk is an
 * ordinary dry village walk, which breaks nothing. With no such cell in reach, or a walk that does not arrive, it is
 * left {@link #REST_TICKS}. Each walk is logged. Its walk is in {@link #activeActorIds} until it ends. Reads blocks in
 * loaded chunks only. Server-thread only.</p>
 */
final class VillagerHarmfulGround {
    static final long CHECK_PERIOD_TICKS = 100L;
    /** How far across a harmless place is looked for, in blocks. */
    static final int REACH_BLOCKS = 4;
    /** How long a resident is left after no place, or a walk that did not arrive. */
    static final long REST_TICKS = 600L;
    /** How long a walk out may run. */
    static final long WALK_TICKS = 400L;

    private final NavigationService navigation;
    private final VillagerQuarrySites.Ground ground;
    private final Logger logger;
    private final Map<ActorId, NavigationRequestId> walks = new HashMap<>();
    private final Map<ActorId, Long> walkStarted = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * @param navigation Core navigation, for the walk out
     * @param ground block reads in loaded chunks
     * @param logger the activity log
     */
    VillagerHarmfulGround(final NavigationService navigation, final VillagerQuarrySites.Ground ground, final Logger logger) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param busy residents another owner drives now
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        this.walks.entrySet().removeIf(walk -> {
            final NavigationState state = this.navigation.status(walk.getValue()).value().map(status -> status.state()).orElse(null);
            final boolean over = state == null || state == NavigationState.ARRIVED || state == NavigationState.FAILED
                || state == NavigationState.CANCELLED || currentTick >= this.walkStarted.getOrDefault(walk.getKey(), currentTick) + WALK_TICKS;
            if (over && state != NavigationState.ARRIVED) {
                this.restUntil.put(walk.getKey(), currentTick + REST_TICKS);
            }
            if (over) {
                this.walkStarted.remove(walk.getKey());
            }
            return over;
        });
        this.restUntil.values().removeIf(until -> until <= currentTick);
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (view.position() == null || busy.contains(actorId) || this.walks.containsKey(actorId) || this.restUntil.containsKey(actorId)) {
                continue;
            }
            final Location at = view.position();
            final World world = view.world();
            final Optional<String> hurting = this.hurting(world, at.getBlockX(), at.getBlockY(), at.getBlockZ());
            if (hurting.isEmpty()) {
                continue;
            }
            final Optional<Location> out = this.nearestHarmless(world, at);
            final String who = view.resident().identityName();
            final String where = at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ();
            if (out.isEmpty()) {
                this.restUntil.put(actorId, currentTick + REST_TICKS);
                this.logger.info(who + " stands in " + hurting.orElseThrow() + " at " + where + " with no harmless place within "
                    + REACH_BLOCKS + " blocks to step to.");
                continue;
            }
            final ApiResult<NavigationRequestId> submitted = this.navigation.submit(
                VillagerNavigationRequests.visit(actorId, out.orElseThrow(), NavigationPriority.ROUTINE));
            if (submitted.value().isEmpty()) {
                this.restUntil.put(actorId, currentTick + REST_TICKS);
                continue;
            }
            this.walks.put(actorId, submitted.value().orElseThrow());
            this.walkStarted.put(actorId, currentTick);
            this.logger.info(who + " stands in " + hurting.orElseThrow() + " at " + where + " and steps out of it to "
                + out.orElseThrow().getBlockX() + "," + out.orElseThrow().getBlockY() + "," + out.orElseThrow().getBlockZ() + ".");
        }
    }

    /** What hurts a body standing at a cell: a harmful block at its feet or head, or magma under it. */
    private Optional<String> hurting(final World world, final int x, final int feet, final int z) {
        for (int y = feet; y <= feet + 1; y++) {
            final Optional<String> block = this.ground.key(world, x, y, z).filter(VillagerHarmfulGround::harmful);
            if (block.isPresent()) {
                return block;
            }
        }
        return this.ground.key(world, x, feet - 1, z).filter("minecraft:magma_block"::equals);
    }

    private Optional<Location> nearestHarmless(final World world, final Location at) {
        Location best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int dx = -REACH_BLOCKS; dx <= REACH_BLOCKS; dx++) {
            for (int dz = -REACH_BLOCKS; dz <= REACH_BLOCKS; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                for (int dy = -1; dy <= 1; dy++) {
                    final int x = at.getBlockX() + dx;
                    final int y = at.getBlockY() + dy;
                    final int z = at.getBlockZ() + dz;
                    final double distance = dx * dx + dz * dz + dy * dy;
                    if (distance < bestDistance && this.harmless(world, x, y, z)) {
                        best = new Location(world, x + 0.5D, y, z + 0.5D);
                        bestDistance = distance;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether a body stands at a cell on solid ground with nothing that hurts at its feet, its head or under it. */
    private boolean harmless(final World world, final int x, final int y, final int z) {
        final Optional<String> under = this.ground.key(world, x, y - 1, z);
        final Optional<String> feet = this.ground.key(world, x, y, z);
        final Optional<String> head = this.ground.key(world, x, y + 1, z);
        if (under.isEmpty() || feet.isEmpty() || head.isEmpty()) {
            return false;
        }
        return !VillagerBodyCells.passable(under.orElseThrow()) && !harmful(under.orElseThrow())
            && !under.orElseThrow().contains("water") && !"minecraft:magma_block".equals(under.orElseThrow())
            && VillagerBodyCells.passable(feet.orElseThrow()) && !harmful(feet.orElseThrow())
            && VillagerBodyCells.passable(head.orElseThrow()) && !harmful(head.orElseThrow());
    }

    private static boolean harmful(final String key) {
        return VillagerGleaning.HARMFUL.contains(key.replace("minecraft:", "").toUpperCase(Locale.ROOT));
    }

    /** @return residents walking out of a harmful block */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.walks.keySet());
    }

    void stop() {
        this.walks.clear();
        this.walkStarted.clear();
        this.restUntil.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }
}
