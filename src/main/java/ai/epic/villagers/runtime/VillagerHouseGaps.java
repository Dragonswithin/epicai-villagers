package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.BlockActivityId;
import ai.epic.core.api.world.BlockActivityRead;
import ai.epic.core.api.world.BlockActivityRequest;
import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.BlockChangeActor;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.BlockHistoryFact;
import ai.epic.core.api.world.BlockHistoryId;
import ai.epic.core.api.world.BlockHistoryRead;
import ai.epic.core.api.world.BlockHistoryRequest;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Puts back the house blocks a village lost without a witnessed blast, by the maintainer's rule of 2026-12-01: "If I'm a player
 * and I wanto move into a village and upgrade the villagers house I should be able to do that without the villagers
 * attempting to rebuild the smaller hut inside that improved house. But I do want villagers to replace bed and repair
 * walls that players just take leaving villagers without a bed or with an unsafe house." In the question dialog he
 * chose "Upgrade only if house is closed": a house whose bed lies in no closed room of Core's building survey is
 * mended whoever opened it; a closed one is left as built only when a player has placed blocks there.
 *
 * <p>Live 2026-12-01 on the test server: a creeper opened a Wallbrook house on 2026-11-16, before repair claims were kept across
 * restarts, and twelve residents of its bed died to the zombies that walked in; the plan still recorded its wall and
 * door, and the block log (CoreProtect) still named the creeper.</p>
 *
 * <p>Once every {@link #LOOK_TICKS}, or {@link #NEXT_HOUSE_TICKS} after one of its houses was read, a village with a
 * completed building survey is looked at: the first of its tracked
 * houses with recorded blocks gone and unclaimed ({@link VillagerVillagePlans#houseGaps}) not read in a game day has those
 * cells read in
 * Core's block history ({@link WorldSurveyService#readBlockHistory}, API 3.52). An open house has every cell claimed.
 * An open house is mended even when the block log gives no answer, since who opened it does not matter there.
 * In a closed house a cell an entity or the world removed (a creeper's blast, fire) is claimed; one a player removed is
 * claimed only when Core's block activity read ({@link WorldSurveyService#readBlockActivity}) finds no player placed
 * blocks around the house in {@link #SINCE}; a cell the log knows nothing of is left. Claims go to the plan owner as
 * blast damage ({@code damage}), which matches them to the plan and hands them to repairs as any blast's. One read
 * runs at a time; Core's refusals for pacing ({@code _too_soon}, {@code _saturated}) wait for the next tick, any
 * other ends the look. Memory only; a restart looks again. Server thread only.</p>
 */
final class VillagerHouseGaps {
    /** How often one village's houses are looked at, in server ticks: a game day. */
    static final long LOOK_TICKS = 24_000L;
    /** How far back the block log is read. */
    static final Duration SINCE = BlockActivityRequest.MAXIMUM_AGE;
    /**
     * How soon a village one of whose houses was just read is looked at again, for its next house: one house a game day
     * left Wallbrook's open house, where twelve residents died, behind another for a whole day.
     */
    static final long NEXT_HOUSE_TICKS = 600L;
    /** How long a read may run before the look is given up. */
    static final long READ_TIMEOUT_TICKS = 1_200L;

    /** The plan owner, as this owner uses it: the houses with gaps, and the intake for claims. */
    interface Plans {
        /** @return the village's houses with gone, unclaimed recorded blocks */
        List<VillagerVillagePlans.HouseGaps> houses(VillagerResidentCapture.Village village);

        /** Claims the cells as blast damage. */
        void claim(String villageKey, List<VillagerVillagePlans.Missing> cells);
    }

    private record Look(VillagerResidentCapture.Village village, VillagerVillagePlans.HouseGaps house, boolean open,
                        long startedTick, BlockHistoryId history, List<VillagerVillagePlans.Missing> playerTaken,
                        BlockActivityId activity) {}

    private final WorldSurveyService survey;
    private final Plans plans;
    private final Function<String, List<SurveyedBuilding>> buildings;
    private final Logger logger;
    private final Map<String, Long> lookedAt = new HashMap<>();
    /** When each house, by its village and bed, was last read: each waits its own game day, so one never starves the rest. */
    private final Map<String, Long> houseReadAt = new HashMap<>();
    private Look look;

    VillagerHouseGaps(final WorldSurveyService survey, final Plans plans, final Function<String, List<SurveyedBuilding>> buildings,
                      final Logger logger) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.plans = Objects.requireNonNull(plans, "plans");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** The production wiring over the plan owner. */
    static Plans of(final VillagerVillagePlans plans) {
        return new Plans() {
            @Override
            public List<VillagerVillagePlans.HouseGaps> houses(final VillagerResidentCapture.Village village) {
                return plans.houseGaps(village, BlockHistoryRequest.MAXIMUM_CELLS);
            }

            @Override
            public void claim(final String villageKey, final List<VillagerVillagePlans.Missing> cells) {
                plans.damage(villageKey, cells);
            }
        };
    }

    /**
     * Follows the running look, or starts the next.
     *
     * @param tick the server tick
     * @param capture the villages now observed
     */
    void tick(final long tick, final VillagerResidentCapture capture) {
        if (this.look != null) {
            this.follow(tick);
            return;
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final Long last = this.lookedAt.get(village.key());
            if (last != null && tick < last + LOOK_TICKS) {
                continue;
            }
            final List<SurveyedBuilding> surveyed = this.buildings.apply(village.key());
            if (surveyed.isEmpty()) {
                // Before Core's building survey completes every house reads open: nothing is judged yet.
                continue;
            }
            final List<VillagerVillagePlans.HouseGaps> houses = this.plans.houses(village);
            // A village with no gaps waits a game day; one with gaps is looked at again soon, for a house whose day is up.
            this.lookedAt.put(village.key(), houses.isEmpty() ? tick : tick - LOOK_TICKS + NEXT_HOUSE_TICKS);
            // Live 2026-12-01 on the test server: the first house was read again and again, its unmatched cells never claimed, while
            // Wallbrook's open house, where a thirteenth resident died, waited behind it.
            final Optional<VillagerVillagePlans.HouseGaps> house = houses.stream()
                .filter(gaps -> tick >= this.houseReadAt.getOrDefault(houseKey(village, gaps), Long.MIN_VALUE / 2) + LOOK_TICKS)
                .findFirst();
            if (house.isEmpty()) {
                continue;
            }
            final VillagerVillagePlans.HouseGaps found = house.orElseThrow();
            final boolean open = surveyed.stream().noneMatch(building -> VillagerDoorBarricade.holds(building, found.bed().x(),
                found.bed().y(), found.bed().z()));
            final ApiResult<BlockHistoryId> submitted = this.survey.readBlockHistory(new BlockHistoryRequest(VillagerOwnership.PLUGIN_KEY,
                village.world().getUID(), found.gaps().stream().map(cell -> new BlockCoordinate(cell.x(), cell.y(), cell.z())).toList(),
                SINCE));
            if (submitted.value().isEmpty()) {
                if (pacing(submitted.code())) {
                    this.lookedAt.remove(village.key());
                } else {
                    this.houseReadAt.put(houseKey(village, found), tick);
                    this.said(village.key(), found, "Core refused the block log read: " + submitted.code());
                }
                return;
            }
            this.look = new Look(village, found, open, tick, submitted.value().orElseThrow(), List.of(), null);
            this.houseReadAt.put(houseKey(village, found), tick);
            return;
        }
    }

    private void follow(final long tick) {
        final Look current = this.look;
        if (tick >= current.startedTick() + READ_TIMEOUT_TICKS) {
            this.look = null;
            this.said(current.village().key(), current.house(), "the block log read took too long");
            return;
        }
        if (current.activity() == null && current.playerTaken().isEmpty()) {
            final ApiResult<BlockHistoryRead> read = this.survey.blockHistory(current.history());
            final BlockActivityState state = read.value().map(BlockHistoryRead::state).orElse(BlockActivityState.FAILED);
            if (state == BlockActivityState.READING) {
                return;
            }
            if (state != BlockActivityState.COMPLETE) {
                this.look = null;
                final String detail = read.value().map(BlockHistoryRead::detail).orElse(read.code());
                if (current.open()) {
                    // An open house is mended whoever opened it: the log only names who. Live 2026-12-01 on the test server Core
                    // failed the read of Wallbrook's open house (block_log_failed), where fourteen residents had died.
                    this.claim(current, current.house().gaps(), "the house is open to the outside; the block log gave no answer ("
                        + detail + ")");
                } else {
                    this.said(current.village().key(), current.house(), "the block log gave no answer (" + detail + ")");
                }
                return;
            }
            this.judge(current, read.value().orElseThrow().facts(), tick);
            return;
        }
        if (current.activity() == null) {
            final VillagerVillagePlans.HouseGaps house = current.house();
            final int radius = Math.min(BlockActivityRequest.MAXIMUM_RADIUS_BLOCKS,
                Math.max(1, Math.max(house.maxX() - house.minX(), house.maxZ() - house.minZ()) / 2 + 2));
            final ApiResult<BlockActivityId> submitted = this.survey.readBlockActivity(new BlockActivityRequest(VillagerOwnership.PLUGIN_KEY,
                VillagerWorldPositions.blockCenter(current.village().world(), (house.minX() + house.maxX()) / 2,
                    (house.minY() + house.maxY()) / 2, (house.minZ() + house.maxZ()) / 2),
                radius, SINCE, BlockActivityRequest.MAXIMUM_PLAYERS));
            if (submitted.value().isPresent()) {
                this.look = new Look(current.village(), house, current.open(), current.startedTick(), current.history(),
                    current.playerTaken(), submitted.value().orElseThrow());
            } else if (!pacing(submitted.code())) {
                this.look = null;
                this.said(current.village().key(), house, "Core refused the read of who built there: " + submitted.code());
            }
            return;
        }
        final ApiResult<BlockActivityRead> read = this.survey.blockActivity(current.activity());
        final BlockActivityState state = read.value().map(BlockActivityRead::state).orElse(BlockActivityState.FAILED);
        if (state == BlockActivityState.READING) {
            return;
        }
        this.look = null;
        if (state != BlockActivityState.COMPLETE) {
            this.said(current.village().key(), current.house(), "the read of who built there gave no answer");
            return;
        }
        final int placed = read.value().orElseThrow().players().stream().mapToInt(player -> player.placed()).sum();
        if (placed > 0) {
            this.logger.info("Village " + current.village().key() + " leaves " + current.playerTaken().size() + " blocks of the house at "
                + at(current.house().bed()) + " as a player left them: the house is closed and a player has built there ("
                + placed + " blocks placed).");
        } else {
            this.claim(current, current.playerTaken(), "a player took them and built nothing there");
        }
    }

    private void judge(final Look current, final List<BlockHistoryFact> facts, final long tick) {
        final Map<BlockCoordinate, VillagerVillagePlans.Missing> cells = new HashMap<>();
        current.house().gaps().forEach(cell -> cells.put(new BlockCoordinate(cell.x(), cell.y(), cell.z()), cell));
        final List<VillagerVillagePlans.Missing> claimed = new ArrayList<>();
        final List<VillagerVillagePlans.Missing> playerTaken = new ArrayList<>();
        final Map<String, Integer> by = new java.util.TreeMap<>();
        for (BlockHistoryFact fact : facts) {
            final VillagerVillagePlans.Missing cell = cells.get(fact.cell());
            if (cell == null) {
                continue;
            }
            final String who = fact.lastRemoval().map(removal -> removal.actor() == BlockChangeActor.ENTITY
                ? removal.entityType().orElse("an entity") : removal.actor().name().toLowerCase(java.util.Locale.ROOT)).orElse("unknown");
            if (current.open()) {
                claimed.add(cell);
                by.merge(who, 1, Integer::sum);
            } else if (fact.lastRemoval().isPresent() && fact.lastRemoval().orElseThrow().actor() != BlockChangeActor.PLAYER) {
                claimed.add(cell);
                by.merge(who, 1, Integer::sum);
            } else if (fact.lastRemoval().isPresent()) {
                playerTaken.add(cell);
            }
        }
        this.claim(current, claimed, (current.open() ? "the house is open to the outside" : "the house is closed")
            + "; the block log names " + by);
        if (claimed.isEmpty() && playerTaken.isEmpty()) {
            this.said(current.village().key(), current.house(), (current.open() ? "the house is open" : "the house is closed")
                + " and the block log names no removal of its " + current.house().gaps().size() + " gone blocks it would mend");
        }
        this.look = playerTaken.isEmpty() ? null : new Look(current.village(), current.house(), current.open(), tick,
            current.history(), List.copyOf(playerTaken), null);
    }

    private void claim(final Look current, final List<VillagerVillagePlans.Missing> cells, final String why) {
        if (cells.isEmpty()) {
            return;
        }
        this.plans.claim(current.village().key(), cells);
        this.logger.info("Village " + current.village().key() + " mends " + cells.size() + " blocks of the house at "
            + at(current.house().bed()) + ": " + why + ".");
    }

    /** Says once a look ended without a claim, and why. */
    private void said(final String village, final VillagerVillagePlans.HouseGaps house, final String why) {
        this.logger.info("Village " + village + " mends nothing of the house at " + at(house.bed()) + " this game day: " + why + ".");
    }

    private static String houseKey(final VillagerResidentCapture.Village village, final VillagerVillagePlans.HouseGaps house) {
        return village.key() + "@" + at(house.bed());
    }

    private static boolean pacing(final String code) {
        return code != null && (code.endsWith("_too_soon") || code.endsWith("_saturated"));
    }

    private static String at(final VillagerVillagePlans.Missing cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    /** Forgets the running look, at a stop. */
    void stop() {
        this.look = null;
        this.lookedAt.clear();
        this.houseReadAt.clear();
    }
}
