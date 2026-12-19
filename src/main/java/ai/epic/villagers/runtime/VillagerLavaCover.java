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
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Covers open lava inside a village (in the question dialog: "Cover village lava", then: "Also can clean
 * up player placed lava"). Live on the test server a lava pool under holed ground beside Wallbrook's meeting well killed seven
 * residents in a day, and Core's way out of lava still left a body burning with no water near.
 *
 * <p>Every {@link #LOOK_TICKS} a village's defended area ({@link VillagerDefendedArea}) is read column by column through
 * {@link Columns} (the top block a body or a fluid stands on, loaded chunks only): a column whose top is lava within
 * {@link #BELOW} blocks below to {@link #ABOVE} above the village's centre is queued, nearest the centre first. One
 * cell at a time per village, a free resident (awake, off duty, driven by no other owner) that carries a full block
 * ({@link VillagerMineBlocks#FILLS}) puts it into the lava with Core's {@code PLACE_BLOCK} and approach, whoever placed
 * the lava, after ending its patrol or stroll. A refused or failed placement makes the village wait
 * {@link #REFUSED_WAIT_TICKS}, a refused cell first in line; a resident refused as suspended is passed over for
 * {@link #SUSPENDED_PASS_TICKS}, and one Core's diagnostics already report shed under load ({@link #suspended}) is not
 * given the job. When no free resident carries one, the first free one by the same order (builders, then others, then
 * guards off duty) wishes for up to {@link #BLOCKS_PER_FETCH} of them ({@link #wishes}, a building need), and
 * {@link VillagerStorehouse} fetches what the village's chests hold; nothing is made or given (the maintainer's no-items rule). A placement Core ends is forgotten either way; one it does not end within {@link #TIMEOUT_TICKS} is
 * cancelled. The column is read again at the next look, so lava that flowed back is queued again. Memory only;
 * server-thread only.</p>
 */
final class VillagerLavaCover {
    /** How often a village's area is read for lava, in server ticks. */
    static final long LOOK_TICKS = 2_400L;
    /** How far below the village's centre lava counts, in blocks. */
    static final int BELOW = 10;
    /** How far above it. */
    static final int ABOVE = 6;
    /** How long a placement may run, approach included. */
    static final long TIMEOUT_TICKS = 1_200L;
    /** How long a village waits after Core refused or failed a placement, in server ticks. */
    static final long REFUSED_WAIT_TICKS = 200L;
    /** How long a resident Core refused because its body is suspended is passed over, in server ticks. */
    static final long SUSPENDED_PASS_TICKS = 1_200L;
    /** How many blocks one resident fetches from the chests for covering at most. */
    static final int BLOCKS_PER_FETCH = 16;
    private static final String PURPOSE = "villagers/lava-cover";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(2);

    /** Reads the top of a column; replaceable in tests. */
    interface Columns {
        /**
         * @return the top block's y and key (lava counts), empty when its chunk is not loaded
         */
        Optional<Top> top(World world, int x, int z);

        /** The production reader over loaded chunks. */
        static Columns paper() {
            return (world, x, z) -> {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return Optional.empty();
                }
                final var block = world.getHighestBlockAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING);
                return Optional.of(new Top(block.getY(), block.getType().getKey().toString()));
            };
        }
    }

    /** A column's top block. */
    record Top(int y, String key) {
    }

    private record Cover(ActorId actor, int x, int y, int z, UUID request, long started) {
    }

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Long> lookedAt = new HashMap<>();
    private final Map<String, Deque<int[]>> lava = new HashMap<>();
    private final Map<String, Cover> covers = new HashMap<>();
    /** Per village, the tick before which no placement starts, after a refusal or failure. */
    private final Map<String, Long> waitUntil = new HashMap<>();
    /** Residents passed over until a tick, after Core refused them as suspended. */
    private final Map<ActorId, Long> passedOver = new HashMap<>();
    /** Per village, the resident wishing for blocks to cover with, and its wish. */
    private final Map<String, Map.Entry<ActorId, VillagerWish>> needs = new HashMap<>();
    private Columns columns = Columns.paper();
    /** Ends a resident's patrol or stroll before Core walks it to the lava (Core takes one route per actor). */
    private java.util.function.Consumer<ActorId> release = actorId -> { };
    /** Whether Core has shed a resident's body under load (its diagnostics' {@code bodySuspended}). */
    private java.util.function.Predicate<ActorId> suspended = actorId -> false;

    VillagerLavaCover(final WorldActionService worldActions, final InventoryService inventory, final Supplier<Instant> clock,
                      final Logger logger) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Sets how a resident's patrol or stroll is ended before it is sent to the lava. */
    void release(final java.util.function.Consumer<ActorId> release) {
        this.release = Objects.requireNonNull(release, "release");
    }

    /** Sets how a resident shed by Core under load is told; such a resident is not given the job. */
    void suspended(final java.util.function.Predicate<ActorId> suspended) {
        this.suspended = Objects.requireNonNull(suspended, "suspended");
    }

    /** Replaces the column reader, for tests. */
    void columns(final Columns columns) {
        this.columns = Objects.requireNonNull(columns, "columns");
    }

    /**
     * @param actorId a resident
     * @return its need for blocks to cover its village's lava with, while it carries none
     */
    java.util.List<VillagerWish> wishes(final ActorId actorId) {
        return this.needs.values().stream().filter(need -> need.getKey().equals(actorId)).map(Map.Entry::getValue).toList();
    }

    /** @return the residents whose placement runs */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.covers.values().stream().map(Cover::actor).toList());
    }

    /**
     * Follows running placements, reads villages whose look is due, and starts the next placement.
     *
     * @param tick the server tick
     * @param capture the residents
     * @param busy residents other owners drive
     */
    void tick(final long tick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (var entry : Map.copyOf(this.covers).entrySet()) {
            this.follow(entry.getKey(), entry.getValue(), tick);
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (tick >= this.lookedAt.getOrDefault(key, Long.MIN_VALUE / 2) + LOOK_TICKS) {
                this.lookedAt.put(key, tick);
                this.look(village);
            }
            if (this.covers.containsKey(key) || tick < this.waitUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final Deque<int[]> queued = this.lava.get(key);
            if (queued == null || queued.isEmpty()) {
                this.needs.remove(key);
                continue;
            }
            final java.util.List<VillagerResidentView> free = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
                    && view.position() != null && !busy.contains(view.actorId())
                    && tick >= this.passedOver.getOrDefault(view.actorId(), Long.MIN_VALUE))
                .sorted(java.util.Comparator.comparingInt(view -> VillagerRepairs.BUILDER_ROLES.contains(view.professionId()) ? 0
                    : VillagerRolePolicyCatalog.isGuardRole(view.professionId()) ? 2 : 1))
                .toList();
            // Core sheds residents under load and refuses their world actions (epicaicore, 2026-12-01: give the job to a
            // running resident instead).
            final Optional<VillagerResidentView> coverer = free.stream()
                .filter(view -> this.fill(view.actorId()).isPresent() && !this.suspended.test(view.actorId())).findFirst();
            if (coverer.isEmpty()) {
                final Map.Entry<ActorId, VillagerWish> held = this.needs.get(key);
                // The fetcher keeps its wish while it walks to the chest, when the storehouse drives it (live 2026-12-01 on the test server:
                // the wish passed from Yara to Tristan the moment she set off).
                final boolean stillFree = held != null && capture.residents().stream().anyMatch(view -> view.actorId().equals(held.getKey())
                    && view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty());
                if (!stillFree && !free.isEmpty()) {
                    final VillagerResidentView fetcher = free.getFirst();
                    this.needs.put(key, Map.entry(fetcher.actorId(), new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
                        VillagerMineBlocks.FILLS, Math.min(queued.size(), BLOCKS_PER_FETCH), 0, "blocks to cover the lava in its village")));
                    this.logger.info(fetcher.resident().identityName() + " fetches blocks to cover the lava in village " + key + ".");
                } else if (!stillFree) {
                    this.needs.remove(key);
                }
                continue;
            }
            this.needs.remove(key);
            final int[] cell = queued.poll();
            if (!this.place(key, coverer.orElseThrow(), cell, tick)) {
                // Live 2026-12-01 on the test server: Georgia's placement was refused actor_navigation_active, and Yara's five in five
                // ticks actor_body_processing_suspended; the cell waits, first in line, and the village waits a while.
                queued.addFirst(cell);
                this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
            }
        }
    }

    private void look(final VillagerResidentCapture.Village village) {
        final VillagerDefendedArea area = village.defendedArea();
        final World world = village.world();
        final int cx = area.center().getBlockX();
        final int cy = area.center().getBlockY();
        final int cz = area.center().getBlockZ();
        final int r = (int) Math.ceil(area.radiusBlocks());
        final java.util.List<int[]> found = new java.util.ArrayList<>();
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                final Optional<Top> top = this.columns.top(world, x, z);
                if (top.isEmpty() || !"minecraft:lava".equals(top.orElseThrow().key())) {
                    continue;
                }
                final int y = top.orElseThrow().y();
                if (y < cy - BELOW || y > cy + ABOVE || !area.contains(x + 0.5D, y, z + 0.5D)) {
                    continue;
                }
                found.add(new int[] {x, y, z});
            }
        }
        found.sort(java.util.Comparator.comparingInt(cell -> (cell[0] - cx) * (cell[0] - cx) + (cell[2] - cz) * (cell[2] - cz)));
        if (!found.isEmpty()) {
            this.logger.info("Village " + village.key() + " finds " + found.size() + " lava cells open inside it, nearest at "
                + found.getFirst()[0] + "," + found.getFirst()[1] + "," + found.getFirst()[2] + ", and covers them.");
        }
        this.lava.put(village.key(), new ArrayDeque<>(found));
    }

    private Optional<ItemKey> fill(final ActorId actor) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(actor).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return VillagerMineBlocks.FILLS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
    }

    private boolean place(final String key, final VillagerResidentView view, final int[] cell, final long tick) {
        final Optional<ItemKey> block = this.fill(view.actorId());
        if (block.isEmpty() || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, view.actorId(), block).succeeded()) {
            return false;
        }
        this.release.accept(view.actorId());
        final UUID id = UUID.randomUUID();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(id), view.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(view.world(), cell[0], cell[1], cell[2]), block, "minecraft:lava",
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        final String what = view.resident().identityName() + " covers the lava at " + cell[0] + "," + cell[1] + "," + cell[2]
            + " with " + block.orElseThrow().value();
        if (submitted.value().isEmpty()) {
            this.logger.info(what + "; refused: " + submitted.code() + ".");
            if ("actor_body_processing_suspended".equals(submitted.code())) {
                // Live 2026-12-01 on the test server: Owen was refused so every ten seconds while Wallbrook's lava waited.
                this.passedOver.put(view.actorId(), tick + SUSPENDED_PASS_TICKS);
            }
            return false;
        }
        this.covers.put(key, new Cover(view.actorId(), cell[0], cell[1], cell[2], id, tick));
        this.logger.info(what + " (request " + id + ").");
        return true;
    }

    private void follow(final String key, final Cover cover, final long tick) {
        final WorldActionRequestId id = new WorldActionRequestId(cover.request());
        if (this.worldActions.receipt(id).value().isPresent()) {
            this.covers.remove(key);
            this.logger.info("Lava at " + cover.x() + "," + cover.y() + "," + cover.z() + " in village " + key + " is covered.");
            return;
        }
        final Optional<WorldActionState> state = this.worldActions.status(id).value().map(status -> status.state());
        if (state.filter(found -> found == WorldActionState.FAILED || found == WorldActionState.REVIEW_REQUIRED).isPresent()) {
            this.covers.remove(key);
            this.waitUntil.put(key, tick + REFUSED_WAIT_TICKS);
            final String detail = this.worldActions.status(id).value().map(status -> status.detailCode()).orElse("failed");
            if ("actor_body_processing_suspended".equals(detail)) {
                this.passedOver.put(cover.actor(), tick + SUSPENDED_PASS_TICKS);
            }
            this.logger.info("Lava at " + cover.x() + "," + cover.y() + "," + cover.z() + " in village " + key + " was not covered: "
                + detail + ".");
        } else if (tick >= cover.started() + TIMEOUT_TICKS) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, id);
            this.covers.remove(key);
        }
    }

    /** Cancels every running placement. */
    void stop() {
        for (Cover cover : this.covers.values()) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(cover.request()));
        }
        this.covers.clear();
        this.needs.clear();
        this.waitUntil.clear();
        this.passedOver.clear();
        this.lava.clear();
        this.lookedAt.clear();
    }
}
