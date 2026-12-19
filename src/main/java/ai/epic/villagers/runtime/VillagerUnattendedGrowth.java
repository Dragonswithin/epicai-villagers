package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.RandomTickCell;
import ai.epic.core.api.world.RandomTickCellResult;
import ai.epic.core.api.world.RandomTickRequest;
import ai.epic.core.api.world.RandomTickResult;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleToIntFunction;
import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.logging.Logger;

/**
 * Lets what a village grows grow while no player is near ("Crops near a village need to grow even
 * without a player near"). Minecraft random-ticks only chunks at entity-ticking level, which a player's own tickets
 * give and a resident body's Core tickets give only round where it stands, so a field nobody stands by stood unripe all
 * day (Fallowmere's 20 sown cells, 0 ripe from 08:57 to 16:00 on 2026-11-14).
 *
 * <p>Which cells: the host's list for each village, which names every field cell the field work knows
 * ({@link VillagerFarmWorkCoordinator}: surveyed fields, built plots and adopted garden cells alike) and the crop above
 * it, the farmland ticked so it dries as vanilla's does where no water is near and the crop so it grows, but no cell whose
 * harvest Core refused {@code player_placed} this run, its block log saying a player planted what grows there
 * ({@code VillagerFarmWorkCoordinator#growableFieldCells}). Completed berry rows add their nine bush cells,
 * guarded by their expected native block key even when Core loads a chunk asynchronously. The harvest owner's known
 * player-placed refusals are excluded. Growth also includes every sapling a forester planted ({@link #planted}), kept
 * until it grows into a tree or is gone. The exact block comes from the original native placement,
 * and a known player sapling at that cell excludes it from growth. An actual player seed edit withdraws this
 * purpose’s outstanding ticks at the cell before a newly planted seed can inherit them. Nothing wild. Farmland a player made inside a survey's reach whose crop the
 * village has not tried to harvest yet still counts as the village's field until Core refuses that harvest.</p>
 *
 * <p>How much: every {@link #PERIOD_TICKS} of a pass in which the villages are awake, each cell is owed the server ticks
 * since the last pass; while the villages rest for want of a player nothing is owed (Minds, as director, 2026-11-14:
 * hunger and all work pause then). A cell's owed span, at most {@link #MAX_OWED_TICKS}, becomes random ticks drawn at
 * vanilla's rate, {@code span × randomTickSpeed / 4096} on average ({@link #draw}), and Core applies them with the
 * block's own random tick ({@code WorldActionService.applyRandomTicks}, Core API 3.1), so light, hydration and
 * neighbours count as vanilla's and only what vanilla would have grown appears. Core refuses a cell whose chunk is
 * ticking already ({@code already_ticking}: Paper grew it) so nothing grows twice, and loads a generated chunk that is
 * not loaded and applies the ticks when it arrives ({@code chunk_loading}), never generating one. A span is spent when
 * Core applied, will apply or refused it for good ({@link #SPENT}) and kept for the next pass only when Core's
 * allowance was spent ({@code budget_exhausted}), less the share of it Core gave before the allowance ran out; a
 * draw of no tick spends it too, as vanilla's ticks would have missed the block. A sapling Core no longer ticks
 * ({@code not_randomly_ticked}, {@code block_changed}) is forgotten.</p>
 *
 * <p>The owed spans and the planted saplings are kept in {@link VillagerGrowthStore}, owed spans every
 * {@link #SAVE_PASSES} passes and at {@link #stop}; a restart credits nothing for the time the server was down.
 * {@code growth.unattended-enabled: false} credits nothing. A call Core refuses whole is said once until one is taken.
 * Server-thread only.</p>
 *
 * <p>Once every {@link #TALLY_TICKS} each village that was asked for has one line tallying Core's answers for its
 * cells ({@code unattended_growth village=<key> asked=N given=N ticks=N already_ticking=N chunk_loading=N
 * budget_exhausted=N other=N}; core-opus, 2026-11-15, to tell which path grew Fallowmere's field): {@code given} cells
 * Core ticked now ({@code ticks} the ticks it applied), {@code chunk_loading} cells it ticks when their chunk arrives,
 * {@code already_ticking} cells Paper ticks, and {@code other} every other refusal, a call refused whole included.</p>
 */
final class VillagerUnattendedGrowth {
    static final long PERIOD_TICKS = 200L;
    /** The longest span a cell is owed: three days, so a long wait for a chunk does not grow a field from nothing at once. */
    static final long MAX_OWED_TICKS = 72_000L;
    static final int SAVE_PASSES = 6;
    static final String PURPOSE = "villagers_unattended_growth";
    /**
     * Core's answers that spend a cell's span (Core API 3.3): it was grown, by Core now or when its chunk has loaded
     * ({@code chunk_loading}), or by Paper ({@code already_ticking}), or it will not grow. Only {@code budget_exhausted}
     * keeps it.
     */
    static final Set<String> SPENT = Set.of("already_ticking", "not_randomly_ticked", "block_changed", "chunk_loading",
        "chunk_not_generated");
    /** How often each village's tally of Core's answers is said, in ticks: once a minute. */
    static final long TALLY_TICKS = 1_200L;
    /** The tally's columns, in the order of the line. */
    private static final List<String> TALLIED = List.of("asked", "given", "ticks", "already_ticking", "chunk_loading", "budget_exhausted", "other");
    /** Each village's tally of Core's answers since it was last said, by column. */
    private final Map<String, Map<String, Integer>> tally = new LinkedHashMap<>();
    private long talliedSince = Long.MIN_VALUE;

    /**
     * One block eligible for unattended growth in its captured world.
     *
     * @param worldId its world
     * @param x block x
     * @param y block y
     * @param z block z
     */
    record Cell(UUID worldId, int x, int y, int z) {
        Cell {
            Objects.requireNonNull(worldId, "worldId");
        }
    }

    private final WorldActionService actions;
    private final Function<String, List<Cell>> fields;
    private final Function<VillagerResidentCapture.Village, List<Cell>> berryRows;
    private final Function<UUID, Optional<Integer>> randomTickSpeed;
    private final DoubleToIntFunction draw;
    private final VillagerGrowthStore store;
    private final Logger logger;
    private final boolean enabled;
    private final Map<Cell, Long> owed = new HashMap<>();
    private final Map<Cell, VillagerGrowthStore.Sapling> saplings = new LinkedHashMap<>();
    private final BiPredicate<Cell, Boolean> growthAllowed;
    private final Map<Cell, VillagerGrowthStore.Sapling> retirementWrites = new HashMap<>();
    private long lastTick = Long.MIN_VALUE;
    private int passes;
    private boolean refusedSaid;

    /**
     * Creates the owner and reads what was owed and planted before.
     *
     * @param actions Core's world actions
     * @param fields the soil and crop cells of the village fields
     * @param berryRows bush cells in the captured village's completed berry rows
     * @param growthAllowed the recorded player-planting exclusion at this exact cell
     * @param randomTickSpeed a world's {@code randomTickSpeed}, empty for a world not loaded
     * @param draw how many random ticks a mean gives, drawn ({@link #poisson} in production)
     * @param store where owed spans and planted saplings are kept
     * @param logger where a refused call is said
     * @param enabled {@code growth.unattended-enabled}
     */
    VillagerUnattendedGrowth(
        final WorldActionService actions,
        final Function<String, List<Cell>> fields,
        final Function<VillagerResidentCapture.Village, List<Cell>> berryRows,
        final BiPredicate<Cell, Boolean> growthAllowed,
        final Function<UUID, Optional<Integer>> randomTickSpeed,
        final DoubleToIntFunction draw,
        final VillagerGrowthStore store,
        final Logger logger,
        final boolean enabled
    ) {
        this.actions = Objects.requireNonNull(actions, "actions");
        this.fields = Objects.requireNonNull(fields, "fields");
        this.berryRows = Objects.requireNonNull(berryRows, "berryRows");
        this.growthAllowed = Objects.requireNonNull(growthAllowed, "growthAllowed");
        this.randomTickSpeed = Objects.requireNonNull(randomTickSpeed, "randomTickSpeed");
        this.draw = Objects.requireNonNull(draw, "draw");
        this.store = Objects.requireNonNull(store, "store");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.enabled = enabled;
        try {
            this.owed.putAll(store.loadOwed());
            this.saplings.putAll(store.loadSaplings());
        } catch (IOException failure) {
            logger.warning("Unattended growth could not read what it owed (" + failure.getMessage() + "); it starts from nothing.");
        }
    }

    /**
     * @param random the source of chance
     * @return a Poisson draw of a mean, which a binomial of many ticks at 1/4096 each is to within a fraction
     */
    static DoubleToIntFunction poisson(final java.util.Random random) {
        return mean -> {
            if (mean <= 0.0D) {
                return 0;
            }
            if (mean > 60.0D) {
                return Math.max(0, (int) Math.round(mean + Math.sqrt(mean) * random.nextGaussian()));
            }
            final double limit = Math.exp(-mean);
            int count = 0;
            double product = random.nextDouble();
            while (product > limit) {
                count++;
                product *= random.nextDouble();
            }
            return count;
        };
    }

    /** Adopts a completed forestry placement. An unavailable journal keeps the receipt eligible for retry. */
    boolean planted(final String villageKey, final WorldActionReceipt receipt) {
        final var at = receipt.target();
        final Cell cell = new Cell(at.worldId(), (int) Math.floor(at.x()), (int) Math.floor(at.y()), (int) Math.floor(at.z()));
        final var seed = new VillagerGrowthStore.Sapling(villageKey, receipt.afterBlockKey(), receipt.requestId().value(), receipt.committedAt());
        try {
            final var adoption = this.store.planted(cell, seed);
            if (adoption != VillagerGrowthStore.Adoption.UNCHANGED) {
                this.owed.remove(cell);
                if (adoption == VillagerGrowthStore.Adoption.ACTIVE) {
                    this.saplings.put(cell, seed);
                } else {
                    this.saplings.remove(cell);
                }
            }
            return true;
        } catch (IOException failure) {
            this.logger.warning("Could not keep the original forester planting " + seed.request() + ": " + failure.getMessage());
            return false;
        }
    }

    /** Retires the edited original and asks Core to discard only this purpose's remaining ticks at this cell. */
    void playerEditedSeed(final Cell cell) {
        final var result = this.actions.cancelPendingRandomTicks(VillagerOwnership.PLUGIN_KEY, PURPOSE, cell.worldId(),
            new BlockCoordinate(cell.x(), cell.y(), cell.z()));
        if (!result.succeeded()) {
            this.logger.warning("Could not withdraw pending growth at " + cell + ": " + result.code());
        }
        this.retireSapling(cell);
    }

    private void retireSapling(final Cell cell) {
        final var original = this.saplings.remove(cell);
        if (original == null) {
            return;
        }
        this.owed.remove(cell);
        this.writeRetirement(cell, original);
    }

    private void writeRetirement(final Cell cell, final VillagerGrowthStore.Sapling original) {
        try {
            this.store.forgetSapling(cell, original);
            this.retirementWrites.remove(cell, original);
        } catch (IOException failure) {
            if (this.retirementWrites.put(cell, original) == null) {
                this.logger.warning("Could not retire sapling " + original.request() + ": " + failure.getMessage());
            }
        }
    }

    /**
     * Credits the awake time since the last pass and asks Core to apply what is owed.
     *
     * @param currentTick server tick
     * @param capture the resident capture, for the villages observed
     * @param resting whether the villages rest this pass for want of a player
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final boolean resting) {
        if (!this.enabled) {
            return;
        }
        if (this.lastTick == Long.MIN_VALUE || resting) {
            this.lastTick = currentTick;
            return;
        }
        if (currentTick - this.lastTick < PERIOD_TICKS) {
            return;
        }
        final long elapsed = currentTick - this.lastTick;
        this.lastTick = currentTick;
        Map.copyOf(this.retirementWrites).forEach(this::writeRetirement);
        final Map<Cell, String> villageOf = new LinkedHashMap<>();
        final Set<Cell> berries = new HashSet<>();
        final var villages = capture.villages();
        for (VillagerResidentCapture.Village village : villages.values()) {
            this.fields.apply(village.key()).forEach(cell -> villageOf.putIfAbsent(cell, village.key()));
            for (Cell cell : this.berryRows.apply(village)) {
                berries.add(cell);
                villageOf.putIfAbsent(cell, village.key());
            }
        }
        this.saplings.forEach((cell, seed) -> {
            if (villages.containsKey(seed.village())) {
                villageOf.putIfAbsent(cell, seed.village());
            }
        });
        final Set<Cell> cells = villageOf.keySet();
        cells.removeIf(cell -> !this.growthAllowed.test(cell, this.saplings.containsKey(cell)));
        // A cell no village lists any more owes nothing.
        this.owed.keySet().retainAll(cells);
        final Map<UUID, List<RandomTickCell>> asked = new LinkedHashMap<>();
        for (Cell cell : cells) {
            final long span = Math.min(MAX_OWED_TICKS, this.owed.getOrDefault(cell, 0L) + elapsed);
            final Optional<Integer> speed = this.randomTickSpeed.apply(cell.worldId());
            if (speed.isEmpty() || speed.orElseThrow() <= 0) {
                this.owed.put(cell, span);
                continue;
            }
            final int ticks = Math.min(RandomTickCell.MAXIMUM_TICKS, this.draw.applyAsInt(span * (double) speed.orElseThrow() / 4096.0D));
            if (ticks <= 0) {
                // Vanilla's ticks would have missed this block over the span too: spent.
                this.owed.remove(cell);
                continue;
            }
            this.owed.put(cell, span);
            final var seed = this.saplings.get(cell);
            final Optional<String> expected = seed != null ? Optional.of(seed.block())
                : berries.contains(cell) ? Optional.of(VillagerFarmPlotSteps.BUSH) : Optional.empty();
            asked.computeIfAbsent(cell.worldId(), ignored -> new ArrayList<>()).add(new RandomTickCell(cell.x(), cell.y(), cell.z(), ticks, expected));
        }
        asked.forEach((worldId, batch) -> this.apply(worldId, batch, villageOf));
        if (++this.passes % SAVE_PASSES == 0) {
            this.save();
        }
        if (this.talliedSince == Long.MIN_VALUE) {
            this.talliedSince = currentTick;
        } else if (currentTick - this.talliedSince >= TALLY_TICKS) {
            this.tally.forEach((village, counts) -> this.logger.info("unattended_growth village=" + village + " "
                + String.join(" ", TALLIED.stream().map(column -> column + "=" + counts.getOrDefault(column, 0)).toList())));
            this.tally.clear();
            this.talliedSince = currentTick;
        }
    }

    /** Adds to a village's tally. */
    private void count(final String village, final String column, final int amount) {
        if (village != null) {
            this.tally.computeIfAbsent(village, ignored -> new LinkedHashMap<>()).merge(column, amount, Integer::sum);
        }
    }

    private void apply(final UUID worldId, final List<RandomTickCell> cells, final Map<Cell, String> villageOf) {
        for (int from = 0; from < cells.size(); from += RandomTickRequest.MAXIMUM_CELLS) {
            final List<RandomTickCell> batch = cells.subList(from, Math.min(cells.size(), from + RandomTickRequest.MAXIMUM_CELLS));
            final ApiResult<RandomTickResult> result = this.actions.applyRandomTicks(
                new RandomTickRequest(VillagerOwnership.PLUGIN_KEY, worldId, batch, PURPOSE));
            batch.forEach(cell -> this.count(villageOf.get(new Cell(worldId, cell.x(), cell.y(), cell.z())), "asked", 1));
            if (!result.succeeded() || result.value().isEmpty()) {
                batch.forEach(cell -> this.count(villageOf.get(new Cell(worldId, cell.x(), cell.y(), cell.z())), "other", 1));
                if (!this.refusedSaid) {
                    this.refusedSaid = true;
                    this.logger.warning("Core refused unattended growth (" + result.code() + "): what is owed is kept and asked again.");
                }
                return;
            }
            this.refusedSaid = false;
            for (RandomTickCellResult cell : result.value().orElseThrow().cells()) {
                final Cell key = new Cell(worldId, cell.x(), cell.y(), cell.z());
                final Optional<String> refusal = cell.refusal();
                final String village = villageOf.get(key);
                if (refusal.isEmpty()) {
                    this.count(village, "given", 1);
                    this.count(village, "ticks", cell.applied());
                } else {
                    this.count(village, TALLIED.contains(refusal.orElseThrow()) ? refusal.orElseThrow() : "other", 1);
                }
                if (refusal.isEmpty() || SPENT.contains(refusal.orElseThrow())) {
                    this.owed.remove(key);
                } else if (cell.applied() > 0) {
                    // Part given before Core's budget ran out: only the share of the span not given stays owed, so no span is
                    // ticked twice (villagers-review, 2026-11-15; never faster than with a player near).
                    final int wanted = batch.stream().filter(asked -> asked.x() == cell.x() && asked.y() == cell.y() && asked.z() == cell.z())
                        .mapToInt(RandomTickCell::ticks).findFirst().orElse(cell.applied());
                    this.owed.computeIfPresent(key, (ignored, span) -> {
                        final long left = wanted <= cell.applied() ? 0L : span * (wanted - cell.applied()) / wanted;
                        return left > 0L ? left : null;
                    });
                }
                if (refusal.filter(code -> code.equals("not_randomly_ticked") || code.equals("block_changed")).isPresent()) {
                    this.retireSapling(key);
                }
            }
        }
    }

    /**
     * The cells a field grows by: each farmland cell, ticked so it dries as vanilla's does where no water is near, and the
     * crop above it.
     *
     * @param farmland a village's field cells
     * @return both cells of each
     */
    static List<Cell> fieldCells(final List<VillagerFarmCell> farmland) {
        return farmland.stream().flatMap(cell -> java.util.stream.Stream.of(new Cell(cell.worldId(), cell.x(), cell.y(), cell.z()),
            new Cell(cell.worldId(), cell.x(), cell.y() + 1, cell.z()))).toList();
    }

    /** @return the span each cell is owed now, for tests and the operator */
    Map<Cell, Long> owed() {
        return Map.copyOf(this.owed);
    }

    /** @return the planted saplings kept, by cell */
    Map<Cell, VillagerGrowthStore.Sapling> saplings() {
        return Map.copyOf(this.saplings);
    }

    /** Stores what is owed; a pass at the next start credits nothing for the time the server was down. */
    void stop() {
        Map.copyOf(this.retirementWrites).forEach(this::writeRetirement);
        if (this.enabled) {
            this.save();
        }
        this.lastTick = Long.MIN_VALUE;
    }

    private void save() {
        try {
            this.store.saveOwed(Map.copyOf(this.owed));
        } catch (IOException failure) {
            this.logger.warning("Unattended growth could not keep what it owes (" + failure.getMessage() + "); a restart forgets it.");
        }
    }
}
