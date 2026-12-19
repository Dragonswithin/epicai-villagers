package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupStance;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Has the resident that broke a barricade block pick the dropped block up before anything else
 * takes it ("villagers are leaving the logs they break to get out of a baracaded
 * house on the ground to be lost every morning. They need to pick this back up to be reused").
 *
 * <p>{@link VillagerBarricadeSteps} passes the exact native yields from confirmed door breaks.
 * Each server-thread worker waits for the doorway to open and for {@link #SETTLE_TICKS}, then
 * picks up the original entities separately. Core checks physical provenance again on pickup.
 * A completed pickup retires that source even if storage accepted only part of it. A confirmed
 * failure may retry only the same original, within {@link #ATTEMPTS} and the server-pressure
 * window. A source-footing refusal permits one guarded pickup from nearby footing on the same server thread. Missing or merged originals cannot be replaced by loose items. The queue is held only
 * during this trip. Ordinary gleaners leave the exact queued originals for the breaker. Preemption, expiry and shutdown relinquish the outstanding pickup.</p>
 */
final class VillagerBarricadeDrops {
    /** Ticks after a resident's last break before its pickup is submitted: the drop's own pickup delay, and time for a second block. */
    static final long SETTLE_TICKS = 20L;
    /** How far from the breaker its drop is looked for, in blocks. */
    static final double RADIUS_BLOCKS = 6.0D;
    /** How long one pickup may run before it is tried again, in ticks. */
    static final long STEP_TICKS = 200L;
    /** Pickups tried for one resident's drops before they are given up. */
    static final int ATTEMPTS = 3;
    /** Ticks before a pickup that met Core's pause for server pressure is asked again. */
    static final long PAUSED_RETRY_TICKS = 100L;
    /**
     * Core's refusals while another request still has the breaker's body: no try, asked again as after a pause (live
     * 2026-11-15 on the new world: Kara, Neil and Wesley each lost their door's blocks after three such refusals).
     */
    static final Set<String> BUSY = Set.of("actor_navigation_active", "navigation_active", "entity_interaction_active",
        "world_action_active", "control_active");
    /** Ticks after the last break past which a paused try counts like any other: a drop lies 6,000 ticks. */
    static final long PAUSED_GIVE_UP_TICKS = 5_000L;

    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final Logger logger;
    private final Map<ActorId, Collecting> collecting = new LinkedHashMap<>();

    /**
     * @param inventory Core inventory, for the pickup and what a resident carries
     * @param outcomes pickup ends learned from Core events
     * @param logger where pickups, and a drop given up, are logged
     */
    VillagerBarricadeDrops(final InventoryService inventory, final VillagerWorkOutcomes outcomes, final Logger logger) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Notes a barricade block a resident broke, whose drop it is to pick up.
     *
     * @param actorId the breaker
     * @param name its name, for log lines
     * @param drop the exact stack and original completed break
     * @param door the cell broken, as {@code x,y,z}
     * @param currentTick server tick
     */
    void broke(final ActorId actorId, final String name, final VillagerBreakYield drop, final String door, final long currentTick) {
        final Collecting drops = this.collecting.computeIfAbsent(actorId, ignored -> new Collecting(name, door, this.carried(actorId)));
        drops.items.addLast(drop);
        drops.readyTick = currentTick + SETTLE_TICKS;
        drops.brokeTick = currentTick;
    }

    /**
     * Submits and follows the pickups.
     *
     * @param currentTick server tick
     * @param breaking residents with a barricade step under way, whose pickup waits for it
     * @param unavailable residents whose emergency or other physical hold takes priority
     * @param capture current resident views for nearby footing checks
     */
    void tick(final long currentTick, final Set<ActorId> breaking, final Set<ActorId> unavailable,
              final VillagerResidentCapture capture) {
        unavailable.forEach(this::release);
        for (Map.Entry<ActorId, Collecting> entry : Map.copyOf(this.collecting).entrySet()) {
            final ActorId actorId = entry.getKey();
            final Collecting drops = entry.getValue();
            if (drops.pending != null) {
                final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(drops.pending);
                if (outcome.isEmpty() && currentTick < drops.stepTick + STEP_TICKS) {
                    continue;
                }
                if (outcome.isEmpty()) {
                    this.logger.warning(drops.name + "'s barricade pickup at " + drops.door + " timed out.");
                    this.release(actorId);
                    continue;
                }
                this.outcomes.forget(drops.pending);
                drops.pending = null;
                if (outcome.orElseThrow().completed()) {
                    final VillagerBreakYield taken = drops.items.removeFirst();
                    this.logger.info(drops.name + " finished its barricade pickup for " + taken.stack().entityId()
                        + " at " + drops.door + "; it carries " + this.carried(actorId) + " barricade blocks ("
                        + drops.carriedBefore + " before it opened the door).");
                    drops.attempts = 0;
                    drops.stanceTried = false;
                } else {
                    this.failed(drops, outcome.orElseThrow().code(), currentTick);
                }
            }
            if (drops.items.isEmpty()) {
                this.collecting.remove(actorId);
                continue;
            }
            if (breaking.contains(actorId) || currentTick < drops.readyTick) {
                continue;
            }
            final VillagerBreakYield next = drops.items.getFirst();
            drops.attempts++;
            final ApiResult<PickupRequestId> submitted = this.submit(actorId, drops, next, capture);
            if (submitted.value().isEmpty()) {
                this.failed(drops, submitted.code(), currentTick);
                if (drops.items.isEmpty()) {
                    this.collecting.remove(actorId);
                } else {
                    drops.readyTick = Math.max(drops.readyTick, currentTick + SETTLE_TICKS);
                }
                continue;
            }
            drops.pending = submitted.value().orElseThrow().value();
            drops.stepTick = currentTick;
            this.outcomes.watch(drops.pending);
        }
    }

    private ApiResult<PickupRequestId> submit(final ActorId actor, final Collecting drops, final VillagerBreakYield yield,
                                              final VillagerResidentCapture capture) {
        final var ordinary = yield.pickup(this.inventory, actor, RADIUS_BLOCKS, "Barricade", this.logger);
        if (ordinary.value().isPresent() || !"item_not_at_a_standing_place".equals(ordinary.code())
            || drops.stanceTried || !capture.complete()) {
            return ordinary;
        }
        final Optional<PickupStance> stance = capture.byActor(actor).flatMap(yield::nearbyStance);
        if (stance.isEmpty()) {
            return ordinary;
        }
        drops.stanceTried = true;
        return yield.pickup(this.inventory, actor, RADIUS_BLOCKS, "Barricade nearby", this.logger, stance);
    }

    private void failed(final Collecting drops, final String code, final long currentTick) {
        if ((VillagerMutations.paused(code) || BUSY.stream().anyMatch(code::contains))
            && currentTick < drops.brokeTick + PAUSED_GIVE_UP_TICKS) {
            drops.attempts--;
            drops.readyTick = currentTick + PAUSED_RETRY_TICKS;
        } else if (drops.attempts >= ATTEMPTS || code.contains("break_origin_changed")
            || code.contains("item_gone") || code.contains("item_not_found")) {
            final VillagerBreakYield lost = drops.items.removeFirst();
            this.logger.warning(drops.name + " left original barricade drop " + lost.stack().entityId() + " at " + drops.door
                + " after " + code + ".");
            drops.attempts = 0;
            drops.stanceTried = false;
        }
    }

    /** @return residents with a dropped barricade block still to pick up, whom no other owner drives */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.collecting.keySet());
    }

    /** Returns the native drop IDs still owned by a breaker, including the active pickup. */
    Set<UUID> reservedItems() {
        return this.collecting.values().stream().flatMap(drops -> drops.items.stream())
            .map(yield -> yield.stack().entityId()).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Releases queued originals and asks Core to stop a pending approach; a committed pickup can finish. */
    private void release(final ActorId actor) {
        final Collecting drops = this.collecting.remove(actor);
        if (drops != null && drops.pending != null) {
            VillagerCoreCancels.pickup(this.inventory, drops.pending);
            this.outcomes.forget(drops.pending);
        }
    }

    /** Ends ownership of all queued pickups on shutdown. */
    void stop() {
        Set.copyOf(this.collecting.keySet()).forEach(this::release);
    }

    private int carried(final ActorId actorId) {
        final Map<ItemKey, Integer> counts = this.inventory.snapshot(actorId).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return VillagerNeedsPolicy.BARRICADE_BLOCKS.stream().mapToInt(item -> counts.getOrDefault(item, 0)).sum();
    }

    /** One resident's drops still on the ground, and its pickup under way. */
    private static final class Collecting {
        private final String name;
        private final String door;
        private final int carriedBefore;
        private final ArrayDeque<VillagerBreakYield> items = new ArrayDeque<>();
        private long readyTick;
        private long brokeTick;
        private int attempts;
        private boolean stanceTried;
        private UUID pending;
        private long stepTick;

        private Collecting(final String name, final String door, final int carriedBefore) {
            this.name = name;
            this.door = door;
            this.carriedBefore = carriedBefore;
        }
    }
}
