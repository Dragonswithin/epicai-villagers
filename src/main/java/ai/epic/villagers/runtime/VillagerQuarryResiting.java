package ai.epic.villagers.runtime;

import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Finds a new quarry site for a village whose quarry is spent: its stair ended and every side of its pit has had one
 * (Minds, as director, 2026-11-15, on Sandwall's miner idle at an ended stair: then a new quarry site outside its wall,
 * sited by the same keep-clear and provenance checks as a pit, inside the twelve-block band). {@link VillagerQuarry}
 * asks; {@link VillagerQuarryProgress#replace} moves the village to the site this gives.
 *
 * <p>A candidate is {@link VillagerQuarrySites}' (just outside the wall, firm, level), and is taken only when its middle
 * lies within {@code VillagerFarmSites.MAX_CLIMB} blocks of the village centre's height, its pit and a margin of
 * {@link #MARGIN_BLOCKS} round it touch none of the boxes the village keeps clear (its buildings, beds, features, plots,
 * quarries old and new, and dirt pits), and it has not been refused lately. Core's block log is then asked once whether
 * any player changed blocks near its middle ({@link VillagerBlockLogAsk}). A player found there refuses the site for {@link #REFUSED_SITE_TICKS}; only the log's own answer that nobody
 * changed blocks there takes it. With no block log to ask (no CoreProtect: {@code block_log_unavailable}), or one that
 * gives no answer, no new site is taken, and the village waits a day before it asks again; said once (Minds, as
 * director, 2026-11-15: unlike a stair from the pit's side, a new site breaks ground nobody's record clears). Each site
 * taken or refused, and a complete look that finds none, is logged once. Pending ground reads are kept eligible. Memory only: a restart asks again. Server-thread only.</p>
 */
final class VillagerQuarryResiting {
    /** How far round a new quarry's pit nothing kept clear may lie, in blocks. */
    static final int MARGIN_BLOCKS = 2;
    /** How long a site a player was active near is not tried again: a day. */
    static final long REFUSED_SITE_TICKS = 24_000L;

    /** Asks Core's block log about a site before it is taken. */
    private final VillagerBlockLogAsk blockLog;
    private final VillagerQuarrySites sites;
    private final Function<String, List<int[]>> keepClear;
    private final Function<String, Optional<VillagerWallPlan>> walls;
    private final Logger logger;
    private final Map<String, Long> refused = new HashMap<>();
    private final Map<String, Boolean> pendingSiteReads = new HashMap<>();
    private final Set<String> noLogSaid = new HashSet<>();
    /** Villages whose block log gave no answer, resting until a tick before they ask again. */
    private final Map<String, Long> restUntil = new HashMap<>();
    private Asking asking;

    /**
     * @param survey Core's world survey, for the block log
     * @param sites the quarry site chooser
     * @param keepClear the boxes a village keeps clear, {@code minX, minZ, maxX, maxZ}
     * @param walls a village's wall plan
     * @param logger the activity log
     */
    VillagerQuarryResiting(
        final WorldSurveyService survey,
        final VillagerQuarrySites sites,
        final Function<String, List<int[]>> keepClear,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final Logger logger
    ) {
        this.blockLog = new VillagerBlockLogAsk(Objects.requireNonNull(survey, "survey"));
        this.sites = Objects.requireNonNull(sites, "sites");
        this.keepClear = Objects.requireNonNull(keepClear, "keepClear");
        this.walls = Objects.requireNonNull(walls, "walls");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Looks for a spent quarry's new site, one step at a time.
     *
     * @param village the village
     * @param currentTick server tick
     * @return the new quarry, nothing dug, once a site has passed every check; empty while one is sought or asked about
     */
    Optional<VillagerQuarryStore.Quarry> look(final VillagerResidentCapture.Village village, final long currentTick) {
        this.refused.values().removeIf(until -> until <= currentTick);
        this.restUntil.values().removeIf(until -> until <= currentTick);
        final String key = village.key();
        if (this.restUntil.containsKey(key)) {
            return Optional.empty();
        }
        if (this.asking != null && !this.asking.village().equals(key)) {
            return Optional.empty();
        }
        if (this.asking == null) {
            final World world = village.world();
            final List<int[]> boxes = this.keepClear.apply(key);
            final var search = this.sites.searchReplacement(world, village.center().getBlockX(),
                village.center().getBlockZ(), village.defendedArea().radiusBlocks(), this.walls.apply(key),
                candidate -> !this.refused.containsKey(siteKey(world, candidate))
                    && Math.abs(candidate.surfaceY() - village.center().getBlockY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                    && clear(candidate, boxes));
            final var site = search.site();
            if (site.isEmpty()) {
                final var previous = this.pendingSiteReads.put(key, search.unread());
                if (!Objects.equals(previous, search.unread())) {
                    if (search.unread()) {
                        this.logger.info("Village " + key + " waits for terrain reads for its next quarry site.");
                    } else {
                        this.logger.info("Village " + key + " finds no new quarry site this look: none just outside its wall is firm, within "
                            + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB + " blocks of its height and clear of what it keeps clear.");
                    }
                }
                return Optional.empty();
            }
            this.pendingSiteReads.remove(key);
            this.asking = new Asking(key, world, site.orElseThrow(), this.blockLog.ask(VillagerWorldPositions.blockCenter(world,
                site.orElseThrow().x(), site.orElseThrow().surfaceY(), site.orElseThrow().z())));
        }
        return this.follow(currentTick);
    }

    /** Asks Core's block log about the site under question, or follows the ask already made. */
    private Optional<VillagerQuarryStore.Quarry> follow(final long currentTick) {
        final Asking asked = this.asking;
        final VillagerBlockLogAsk.Result said = this.blockLog.follow(asked.ask(), currentTick);
        return switch (said.answer()) {
            case WAITING -> Optional.empty();
            case NO_ANSWER -> this.unanswered(asked, said.why(), currentTick);
            case PLAYERS -> {
                this.refused.put(siteKey(asked.world(), asked.site()), currentTick + REFUSED_SITE_TICKS);
                this.logger.info("Village " + asked.village() + " takes no new quarry site at " + asked.site().x() + "," + asked.site().surfaceY()
                    + "," + asked.site().z() + ": " + said.player().orElse("a player") + " changed blocks within "
                    + VillagerBlockLogAsk.RADIUS_BLOCKS + " blocks of it in the last " + VillagerBlockLogAsk.AGE.toDays() + " days.");
                this.asking = null;
                yield Optional.empty();
            }
            case CLEAR -> {
                this.noLogSaid.remove(asked.village());
                yield this.take(asked, said.why());
            }
        };
    }

    /** No answer from the block log: no new site is taken, and the village rests a day before it asks again. */
    private Optional<VillagerQuarryStore.Quarry> unanswered(final Asking asked, final String why, final long currentTick) {
        this.asking = null;
        this.restUntil.put(asked.village(), currentTick + REFUSED_SITE_TICKS);
        if (this.noLogSaid.add(asked.village())) {
            this.logger.info("Village " + asked.village() + " takes no new quarry site: " + why + ", and without it nothing says nobody built"
                + " there; a stair from its pit's sides still is dug.");
        }
        return Optional.empty();
    }

    private Optional<VillagerQuarryStore.Quarry> take(final Asking asked, final String why) {
        this.asking = null;
        this.logger.info("Village " + asked.village() + " takes a new quarry site at " + asked.site().x() + "," + asked.site().surfaceY() + ","
            + asked.site().z() + ", its stair leading " + "ESWN".charAt(asked.site().direction()) + " (" + why + ").");
        return Optional.of(asked.site());
    }

    /** Whether a site's pit, with {@link #MARGIN_BLOCKS} round it, touches none of the boxes kept clear. */
    static boolean clear(final VillagerQuarryStore.Quarry site, final List<int[]> boxes) {
        final int reach = VillagerQuarrySites.PIT_HALF + MARGIN_BLOCKS;
        return boxes.stream().noneMatch(box -> site.x() + reach >= box[0] && site.x() - reach <= box[2]
            && site.z() + reach >= box[1] && site.z() - reach <= box[3]);
    }

    private static String siteKey(final World world, final VillagerQuarryStore.Quarry site) {
        return world.getUID() + ":" + site.x() + ":" + site.z();
    }

    private record Asking(String village, World world, VillagerQuarryStore.Quarry site, VillagerBlockLogAsk.Ask ask) {
    }
}
