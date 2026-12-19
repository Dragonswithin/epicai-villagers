package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.population.VillagerDeathPlaceStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Remembers where a mob killed a resident, so that no replacement is put at a bed nearby while the
 * killer may still stand there (live 2026-11-12 on the test server: a zombie stood in a house by day, and a
 * replacement that appeared at its bed there lived six seconds; five residents died in that house).
 * {@code VillagerReplacementCoordinator} asks {@link #holds} for each bed before it provisions a body.
 *
 * <p>The host reports each death by a mob with the place the resident last stood ({@link #died}). A
 * place is given up once a resident has seen it clear: every {@link #CHECK_PERIOD_TICKS} an awake
 * resident standing within {@link #WITNESS_BLOCKS} of it has its scene read from Core
 * ({@code perception().scene}), and when that scene marks nothing hostile within
 * {@link #HOLD_BLOCKS} of the place, the place goes. A scene holds only what the resident sees, so a
 * mob behind a wall is missed; and nothing is read where no resident comes near. A place is
 * therefore also given up at the second dawn after the death, seen or not (Minds, 2026-11-12: "no
 * longer than until the next morning after that"): the first dawn is when the replacement would
 * come anyway. The places are kept in {@link VillagerDeathPlaceStore}, since the hold must outlive a
 * restart. Server-thread only.</p>
 */
public final class VillagerDeathPlaces {
    /** How near a place of death a bed gets no replacement, and how near it a hostile keeps it held, in blocks. */
    public static final double HOLD_BLOCKS = 16.0D;
    /** How near the place a resident must stand for its scene to count as having seen it, in blocks. */
    static final double WITNESS_BLOCKS = 12.0D;
    static final long CHECK_PERIOD_TICKS = 100L;
    private static final long DAY_TICKS = 24_000L;

    private final Function<ActorId, ApiResult<PerceptionSnapshot>> scenes;
    private final VillagerDeathPlaceStore store;
    private final Logger logger;
    private final List<VillagerDeathPlaceStore.Row> places = new ArrayList<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the memory and reads the stored places.
     *
     * @param scenes Core's scene of a resident
     * @param store where the places are kept
     * @param logger plugin logger
     */
    public VillagerDeathPlaces(
        final Function<ActorId, ApiResult<PerceptionSnapshot>> scenes, final VillagerDeathPlaceStore store, final Logger logger
    ) {
        this.scenes = Objects.requireNonNull(scenes, "scenes");
        this.store = Objects.requireNonNull(store, "store");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.places.addAll(store.load());
        } catch (IOException failure) {
            logger.warning("Places of death not read (" + failure.getMessage() + "); replacements near them are not held.");
        }
    }

    /**
     * Records where a mob killed a resident.
     *
     * @param worldId the world
     * @param x where it last stood
     * @param y where it last stood
     * @param z where it last stood
     * @param fullTime the world's full time now
     */
    public void died(final UUID worldId, final double x, final double y, final double z, final long fullTime) {
        // Given up at the second dawn after the death: the first is when a replacement comes anyway.
        this.places.add(new VillagerDeathPlaceStore.Row(worldId, x, y, z, (Math.floorDiv(fullTime, DAY_TICKS) + 2L) * DAY_TICKS));
        this.logger.info("Replacements wait at beds within " + (int) HOLD_BLOCKS + " blocks of " + point(x, y, z)
            + ", where a mob killed a resident, until a resident sees the place clear.");
        this.save();
    }

    /**
     * @param worldId a bed's world
     * @param x the bed
     * @param y the bed
     * @param z the bed
     * @return whether a place of death not yet seen clear lies within {@link #HOLD_BLOCKS} of the bed
     */
    public boolean holds(final UUID worldId, final int x, final int y, final int z) {
        return this.places.stream().anyMatch(place -> place.worldId().equals(worldId)
            && distance(place, x + 0.5D, y, z + 0.5D) <= HOLD_BLOCKS);
    }

    /** @return how many places are held now */
    public int held() {
        return this.places.size();
    }

    /**
     * Gives up each place a resident now sees clear, and each whose time is over.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        this.tick(currentTick, capture.residents(), id -> capture.residents().stream()
            .map(VillagerResidentView::world).filter(world -> world.getUID().equals(id)).findFirst().orElse(null));
    }

    /** Uses loaded world time even when no resident survives. At empty-server rest the host supplies no witnesses. */
    void tick(final long currentTick, final List<VillagerResidentView> witnesses,
              final Function<UUID, org.bukkit.World> worlds) {
        if (this.places.isEmpty() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        boolean changed = false;
        for (Iterator<VillagerDeathPlaceStore.Row> each = this.places.iterator(); each.hasNext();) {
            final VillagerDeathPlaceStore.Row place = each.next();
            final org.bukkit.World world = worlds.apply(place.worldId());
            final String why;
            // A hold ends at the second dawn after the death; one with more than two days to run was made before the
            // world's clock was set back, and counts as over.
            if (world != null && (world.getFullTime() >= place.untilFullTime()
                || place.untilFullTime() - world.getFullTime() > 2L * DAY_TICKS)) {
                why = "its time is over, though nobody saw it clear";
            } else {
                why = witnesses.stream().filter(view -> view.position() != null && view.world().getUID().equals(place.worldId())
                        && view.phase() == VillagerDailyPhase.ACTIVE
                        && distance(place, view.position().getX(), view.position().getY(), view.position().getZ()) <= WITNESS_BLOCKS)
                    .findFirst().flatMap(view -> this.scenes.apply(view.actorId()).value()
                        .filter(scene -> scene.entities().stream().noneMatch(fact -> Boolean.parseBoolean(fact.traits().get("hostile"))
                            && distance(place, fact.position()) <= HOLD_BLOCKS))
                        .map(scene -> view.resident().identityName() + " sees it clear"))
                    .orElse(null);
            }
            if (why != null) {
                each.remove();
                changed = true;
                this.logger.info("Replacements no longer wait near " + point(place.x(), place.y(), place.z()) + ": " + why + ".");
            }
        }
        if (changed) {
            this.save();
        }
    }

    private void save() {
        try {
            this.store.replace(this.places);
        } catch (IOException failure) {
            this.logger.warning("Places of death not stored (" + failure.getMessage() + "); a restart forgets them.");
        }
    }

    private static double distance(final VillagerDeathPlaceStore.Row place, final WorldPosition position) {
        return distance(place, position.x(), position.y(), position.z());
    }

    private static double distance(final VillagerDeathPlaceStore.Row place, final double x, final double y, final double z) {
        final double dx = place.x() - x;
        final double dy = place.y() - y;
        final double dz = place.z() - z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static String point(final double x, final double y, final double z) {
        return (int) Math.floor(x) + "," + (int) Math.floor(y) + "," + (int) Math.floor(z);
    }
}
