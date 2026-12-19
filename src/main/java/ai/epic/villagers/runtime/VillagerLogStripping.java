package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerRecipeBook;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Strips logs with an axe for a village's repairs, as a player does (in the question dialog: stripped logs
 * "Vanilla way", "logs are stripped with an axe"). An audit of the test server's house plans found stripped logs among their
 * blocks and no way for a village to get one.
 *
 * <p>While a village's repairs wait on a stripped log ({@code shortItems}, {@link VillagerRepairs#shortItems}), a free
 * resident (awake, off duty, driven by no other owner) that carries an axe and a log of that wood does it in three Core
 * steps beside where it stands: it places the log ({@code PLACE_BLOCK} into an open cell with ground under it), strips it
 * ({@code USE_ITEM_ON_BLOCK} with the axe in hand, the log expected), and breaks the stripped log with the axe, then asks
 * Core to pick up that break's own drop ({@link VillagerBreakYield}). Each step waits for Core's receipt; one refused,
 * failed or not ended within {@link #STEP_TIMEOUT_TICKS} makes the village wait {@link #REFUSED_WAIT_TICKS}, and a log left
 * placed or stripped is broken by the next try. When no free resident with an axe carries the log, the first free one with
 * an axe wishes for {@link #LOGS_PER_FETCH} of that wood ({@link #wishes}), which the storehouse fetches from the village's
 * chests; nothing is made or given. After one is made the village waits {@link #MADE_WAIT_TICKS}, and makes none while a
 * resident with an axe still carries one of that wood, so the repair takes it before another log is spent. Memory only;
 * server-thread only.</p>
 */
final class VillagerLogStripping {
    /** How long one Core step may run, approach included. */
    static final long STEP_TIMEOUT_TICKS = 600L;
    /** How long a village waits after a refused or failed step, in server ticks. */
    static final long REFUSED_WAIT_TICKS = 600L;
    /**
     * How long a village waits after a stripped log is made, so the repair that waited on it takes it before another is
     * made: until then the repair still reads as waiting.
     */
    static final long MADE_WAIT_TICKS = 1_200L;
    /** How many logs one resident fetches from the chests for stripping. */
    static final int LOGS_PER_FETCH = 4;
    private static final String PURPOSE = "villagers/strip-log";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(2);

    /** Reads one block's key, empty when its chunk is not loaded; replaceable in tests. */
    interface Blocks {
        Optional<String> key(World world, int x, int y, int z);

        /** The production reader over loaded chunks. */
        static Blocks paper() {
            return (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4)
                ? Optional.of(world.getBlockAt(x, y, z).getType().getKey().toString()) : Optional.empty();
        }
    }

    /** The step a village's stripping is on. */
    enum Stage { PLACE, STRIP, BREAK }

    private record Job(ActorId actor, World world, String wood, int x, int y, int z, Stage stage, UUID request, long started) {
    }

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final Function<String, Set<ItemKey>> shortItems;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Job> jobs = new HashMap<>();
    private final Map<String, Long> waitUntil = new HashMap<>();
    private final Map<String, Map.Entry<ActorId, VillagerWish>> needs = new HashMap<>();
    private Blocks blocks = Blocks.paper();

    VillagerLogStripping(final WorldActionService worldActions, final InventoryService inventory,
                         final Function<String, Set<ItemKey>> shortItems, final Supplier<Instant> clock, final Logger logger) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.shortItems = Objects.requireNonNull(shortItems, "shortItems");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Replaces the block reader, for tests. */
    void blocks(final Blocks blocks) {
        this.blocks = Objects.requireNonNull(blocks, "blocks");
    }

    /** @return a resident's need for logs to strip, while it carries none of the wood a repair waits on */
    List<VillagerWish> wishes(final ActorId actorId) {
        return this.needs.values().stream().filter(need -> need.getKey().equals(actorId)).map(Map.Entry::getValue).toList();
    }

    /** @return the residents whose stripping step runs */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.jobs.values().stream().map(Job::actor).toList());
    }

    /**
     * Follows running steps and starts a village's next.
     *
     * @param tick the server tick
     * @param capture the residents
     * @param busy residents other owners drive
     */
    void tick(final long tick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (var entry : Map.copyOf(this.jobs).entrySet()) {
            this.follow(entry.getKey(), entry.getValue(), tick, capture);
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.jobs.containsKey(key) || tick < this.waitUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final Optional<String> wood = this.shortItems.apply(key).stream().map(ItemKey::value)
                .filter(item -> item.startsWith("minecraft:stripped_") && item.endsWith("_log"))
                .map(item -> item.substring("minecraft:stripped_".length(), item.length() - "_log".length()))
                .filter(VillagerRecipeBook.WOODS::contains).sorted().findFirst();
            if (wood.isEmpty()) {
                this.needs.remove(key);
                continue;
            }
            final ItemKey log = new ItemKey("minecraft:" + wood.orElseThrow() + "_log");
            final List<VillagerResidentView> withAxe = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
                    && view.position() != null && !busy.contains(view.actorId()) && this.axe(view.actorId()).isPresent())
                .sorted(Comparator.comparing(view -> view.actorId().value()))
                .toList();
            final ItemKey stripped = new ItemKey("minecraft:stripped_" + wood.orElseThrow() + "_log");
            if (withAxe.stream().anyMatch(view -> this.carried(view.actorId()).getOrDefault(stripped, 0) > 0)) {
                // One made is still in a pocket, on its way to the repair.
                continue;
            }
            final Optional<VillagerResidentView> stripper = withAxe.stream()
                .filter(view -> this.carried(view.actorId()).getOrDefault(log, 0) > 0).findFirst();
            if (stripper.isEmpty()) {
                if (!withAxe.isEmpty() && !this.needs.containsKey(key)) {
                    this.needs.put(key, Map.entry(withAxe.getFirst().actorId(), new VillagerWish(VillagerWishKind.NEED,
                        VillagerWishPurpose.BUILDING, List.of(log), LOGS_PER_FETCH, 0, "logs to strip for its village's repairs")));
                    this.logger.info(withAxe.getFirst().resident().identityName() + " fetches " + log.value()
                        + " to strip for village " + key + "'s repairs.");
                }
                continue;
            }
            this.needs.remove(key);
            final VillagerResidentView view = stripper.orElseThrow();
            final Optional<int[]> cell = this.spot(view);
            if (cell.isEmpty()) {
                this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
                continue;
            }
            this.step(key, new Job(view.actorId(), view.world(), wood.orElseThrow(), cell.orElseThrow()[0], cell.orElseThrow()[1],
                cell.orElseThrow()[2], Stage.PLACE, null, tick), view, tick);
        }
    }

    /** An open cell with ground under it beside where the resident stands. */
    private Optional<int[]> spot(final VillagerResidentView view) {
        final int x = view.position().getBlockX();
        final int y = view.position().getBlockY();
        final int z = view.position().getBlockZ();
        for (int[] side : new int[][] {{1, 0}, {0, 1}, {-1, 0}, {0, -1}}) {
            final int cx = x + side[0];
            final int cz = z + side[1];
            final boolean open = this.blocks.key(view.world(), cx, y, cz).filter("minecraft:air"::equals).isPresent();
            final boolean ground = this.blocks.key(view.world(), cx, y - 1, cz)
                .filter(below -> !below.equals("minecraft:air") && !below.endsWith("water") && !below.endsWith("lava")).isPresent();
            if (open && ground) {
                return Optional.of(new int[] {cx, y, cz});
            }
        }
        return Optional.empty();
    }

    private void step(final String key, final Job job, final VillagerResidentView view, final long tick) {
        final ItemKey log = new ItemKey("minecraft:" + job.wood() + "_log");
        final Optional<ItemKey> held = job.stage() == Stage.PLACE ? Optional.of(log) : this.axe(job.actor());
        if (held.isEmpty() || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, job.actor(), held).succeeded()) {
            this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
            return;
        }
        final WorldActionKind kind = switch (job.stage()) {
            case PLACE -> WorldActionKind.PLACE_BLOCK;
            case STRIP -> WorldActionKind.USE_ITEM_ON_BLOCK;
            case BREAK -> WorldActionKind.BREAK_BLOCK;
        };
        final String expected = switch (job.stage()) {
            case PLACE -> "minecraft:air";
            case STRIP -> log.value();
            case BREAK -> "minecraft:stripped_" + job.wood() + "_log";
        };
        final UUID id = UUID.randomUUID();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(id), job.actor(), kind, VillagerWorldPositions.blockCenter(job.world(), job.x(), job.y(), job.z()),
            held, expected, new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(), Set.of(kind),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        final String what = view.resident().identityName() + " " + switch (job.stage()) {
            case PLACE -> "sets down " + log.value() + " to strip";
            case STRIP -> "strips the log";
            case BREAK -> "takes up the stripped log";
        } + " at " + job.x() + "," + job.y() + "," + job.z() + " for village " + key + "'s repairs";
        if (submitted.value().isEmpty()) {
            this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
            this.logger.info(what + "; refused: " + submitted.code() + ".");
            return;
        }
        this.jobs.put(key, new Job(job.actor(), job.world(), job.wood(), job.x(), job.y(), job.z(), job.stage(), id, tick));
        this.logger.info(what + ".");
    }

    private void follow(final String key, final Job job, final long tick, final VillagerResidentCapture capture) {
        final WorldActionRequestId id = new WorldActionRequestId(job.request());
        if (this.worldActions.receipt(id).value().isPresent()) {
            this.jobs.remove(key);
            if (job.stage() == Stage.BREAK) {
                VillagerBreakYield.read(this.worldActions, id, job.actor(), job.world().getUID(), job.x(), job.y(), job.z()).stream()
                    .filter(yield -> yield.stack().item().value().equals("minecraft:stripped_" + job.wood() + "_log")).findFirst()
                    .ifPresent(yield -> yield.pickup(this.inventory, job.actor(), 16, "Stripped log", this.logger));
                this.logger.info("A stripped " + job.wood() + " log is made for village " + key + "'s repairs.");
                this.waitUntil.put(key, tick + MADE_WAIT_TICKS);
                return;
            }
            final Stage next = job.stage() == Stage.PLACE ? Stage.STRIP : Stage.BREAK;
            final Job following = new Job(job.actor(), job.world(), job.wood(), job.x(), job.y(), job.z(), next, null, tick);
            capture.byActor(job.actor()).ifPresentOrElse(view -> this.step(key, following, view, tick),
                () -> this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS));
            return;
        }
        final Optional<WorldActionState> state = this.worldActions.status(id).value().map(status -> status.state());
        if (state.filter(found -> found == WorldActionState.FAILED || found == WorldActionState.REVIEW_REQUIRED).isPresent()
            || tick >= job.started() + STEP_TIMEOUT_TICKS) {
            if (state.isEmpty() || state.orElseThrow() != WorldActionState.FAILED) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, id);
            }
            this.jobs.remove(key);
            this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
            this.logger.info("Stripping a " + job.wood() + " log for village " + key + " stopped at its " + job.stage().name()
                .toLowerCase(java.util.Locale.ROOT) + " step: " + this.worldActions.status(id).value().map(status -> status.detailCode())
                    .orElse("timed_out") + ".");
        }
    }

    private Map<ItemKey, Integer> carried(final ActorId actor) {
        return this.inventory.snapshot(actor).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }

    private Optional<ItemKey> axe(final ActorId actor) {
        return this.carried(actor).entrySet().stream().filter(entry -> entry.getValue() > 0 && entry.getKey().value().endsWith("_axe"))
            .map(Map.Entry::getKey).sorted(Comparator.comparing(ItemKey::value)).findFirst();
    }

    /** Cancels every running step. */
    void stop() {
        for (Job job : this.jobs.values()) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(job.request()));
        }
        this.jobs.clear();
        this.needs.clear();
        this.waitUntil.clear();
    }
}
