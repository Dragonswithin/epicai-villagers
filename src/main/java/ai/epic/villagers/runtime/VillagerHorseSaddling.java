package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.control.EntityInteractionRequest;
import ai.epic.core.api.control.HorseTamingSnapshot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Puts a saddle on every horse a village tamed (in the question dialog: "Residents saddle them",
 * then "Every tamed horse", "A crafter, from spare stock" and "Trade for it"), so Core, which rides only a tamed,
 * saddled horse, can let residents ride the village's own horses.
 *
 * <p>Every {@link #CHECK_TICKS} it reads the village's loaded horses through the same survey mount taming uses
 * ({@link VillagerMountSurvey.Reader}) and Core's native horse snapshot: an adult, riderless {@code minecraft:horse},
 * tamed and owned by a current body of the village, standing inside one of the village's built, closed horse pens
 * ({@link #pens}; a holding area first, so a horse does not wander off), whose saddle slot
 * {@link Saddles} reads empty. For each village
 * with such a horse one crop farmer carries the job, the horse's own tamer when it is a farmer of the village, else the
 * first farmer, busy or not. A farmer that carries no saddle publishes one {@code WANT} for {@code minecraft:saddle}
 * ({@link #wishes}): the village crafter makes wants after every need, from materials the village holds
 * ({@code VillagerCrafting}), and the village trader shops for it when the village cannot
 * ({@code VillagerTraderPlanner}). A farmer that carries one and is free (awake, off duty, not driven by other work,
 * its village not alarmed) holds it and asks Core for one
 * {@code USE_HELD_ITEM} on the horse; Core walks it there and applies the saddle as a player's click does.</p>
 *
 * <p>Only the horse's real saddle slot ends the job: a request that completes leaves the farmer free, and the next
 * check reads the horse again, so a lost reply, a refusal or another player's saddle cannot saddle twice or mark a
 * horse done. One request at a time across all villages; a farmer that stops being free has its request cancelled
 * ({@link #preempt}). Nothing is stored: after a restart the check simply reads the horses again. Runs only under
 * {@code livestock.enabled}. Server-thread only.</p>
 */
final class VillagerHorseSaddling {
    static final ItemKey SADDLE = new ItemKey("minecraft:saddle");
    static final String HORSE = "minecraft:horse";
    static final long CHECK_TICKS = 100L;
    static final long REST_TICKS = 600L;

    /** Whether a loaded horse wears a saddle now; empty when it cannot be read. */
    @FunctionalInterface
    interface Saddles {
        Optional<Boolean> saddled(UUID horse);
    }

    private record Attempt(ActorId actor, UUID horse, ControlRequestId request) { }

    private final ControlService control;
    private final InventoryService inventory;
    private final VillagerMountSurvey.Reader targets;
    private final Saddles saddles;
    private final Consumer<ActorId> release;
    private final Logger logger;
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private final Map<UUID, Long> resting = new HashMap<>();
    private final java.util.Set<UUID> announced = new java.util.HashSet<>();
    private Attempt attempt;
    private long nextCheck;
    private java.util.function.Function<VillagerResidentView, List<VillagerAnimalPenStore.Plan>> pens = view -> List.of();

    /** The village's built, closed pens; only a horse standing inside a horse pen is saddled. */
    void pens(final java.util.function.Function<VillagerResidentView, List<VillagerAnimalPenStore.Plan>> pens) {
        this.pens = java.util.Objects.requireNonNull(pens);
    }

    VillagerHorseSaddling(final ControlService control, final InventoryService inventory, final VillagerMountSurvey.Reader targets,
        final Saddles saddles, final Consumer<ActorId> release, final Logger logger) {
        this.control = control;
        this.inventory = inventory;
        this.targets = targets;
        this.saddles = saddles;
        this.release = release;
        this.logger = logger;
    }

    /** Reads a horse's saddle slot through Paper; a read, never a change. */
    static Saddles paper() {
        return horse -> Optional.ofNullable(org.bukkit.Bukkit.getEntity(horse))
            .filter(entity -> entity instanceof org.bukkit.entity.AbstractHorse && entity.isValid())
            .map(entity -> {
                final var saddle = ((org.bukkit.entity.AbstractHorse) entity).getInventory().getSaddle();
                return saddle != null && !saddle.getType().isAir();
            });
    }

    /** The current Core interaction for this exact body and horse, while this owner is following it. */
    Optional<ControlRequestId> requestFor(ActorId actor, UUID horse) {
        return attempt != null && attempt.actor().equals(actor) && attempt.horse().equals(horse)
            ? Optional.of(attempt.request()) : Optional.empty();
    }

    Set<ActorId> activeActorIds() {
        return this.attempt == null ? Set.of() : Set.of(this.attempt.actor());
    }

    List<VillagerWish> wishes(final ActorId actor) {
        return this.wishes.getOrDefault(actor, List.of());
    }

    void tick(final long tick, final VillagerResidentCapture capture, final boolean enabled, final Set<ActorId> busy,
        final Set<String> alarmed, final boolean allowNew) {
        if (this.attempt != null) {
            this.follow(tick, capture, enabled, busy, alarmed);
        }
        if (!enabled || !capture.complete()) {
            this.wishes.clear();
            return;
        }
        if (tick < this.nextCheck) {
            return;
        }
        this.nextCheck = tick + CHECK_TICKS;
        this.wishes.clear();
        final Map<String, List<VillagerResidentView>> villages = capture.residents().stream()
            .collect(Collectors.groupingBy(VillagerResidentView::villageKey));
        for (var village : villages.values()) {
            final Set<UUID> bodies = village.stream().flatMap(view -> body(view).stream()).collect(Collectors.toSet());
            // Any crop farmer of the village may want the saddle; only a free one puts it on.
            final List<VillagerResidentView> farmers = village.stream()
                .filter(view -> VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) && view.position() != null
                    && body(view).isPresent())
                .sorted(Comparator.comparing(view -> view.actorId().value().toString())).toList();
            if (farmers.isEmpty()) {
                continue;
            }
            final Optional<HorseTamingSnapshot> unsaddled = this.unsaddled(farmers.getFirst(), bodies, tick);
            if (unsaddled.isEmpty()) {
                continue;
            }
            final HorseTamingSnapshot horse = unsaddled.orElseThrow();
            final VillagerResidentView farmer = farmers.stream().filter(view -> body(view).equals(horse.owner()))
                .findFirst().orElse(farmers.getFirst());
            final int carried = this.inventory.snapshot(farmer.actorId()).value()
                .map(stock -> stock.aggregateCounts().getOrDefault(SADDLE, 0)).orElse(-1);
            if (carried < 0) {
                continue;
            }
            if (carried == 0) {
                this.wishes.put(farmer.actorId(), List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
                    List.of(SADDLE), 1, 0, "a farmer wants a saddle for a village horse")));
                if (this.announced.add(horse.target())) {
                    this.logger.info(farmer.resident().identityName() + " wants a saddle for the village horse " + horse.target() + ".");
                }
                continue;
            }
            if (this.attempt == null && allowNew && this.free(farmer, busy, alarmed)) {
                this.saddle(farmer, horse, tick);
            }
        }
    }

    private Optional<HorseTamingSnapshot> unsaddled(final VillagerResidentView view, final Set<UUID> bodies, final long tick) {
        for (UUID candidate : this.targets.candidates(view)) {
            if (tick < this.resting.getOrDefault(candidate, Long.MIN_VALUE)) {
                continue;
            }
            final var read = this.control.horseSnapshot(candidate).value();
            if (read.isEmpty()) {
                continue;
            }
            final HorseTamingSnapshot horse = read.orElseThrow();
            if (!horse.target().equals(candidate) || !horse.typeKey().equals(HORSE) || !horse.adult() || !horse.tamed()
                || !horse.riders().isEmpty() || !horse.position().worldId().equals(view.world().getUID())
                || horse.owner().filter(bodies::contains).isEmpty()) {
                continue;
            }
            if (this.pens.apply(view).stream().noneMatch(pen -> pen.animal().equals(HORSE) && pen.village().equals(view.villageKey())
                && VillagerPenStockingTruth.inside(pen, horse.position()))) {
                continue;
            }
            if (this.saddles.saddled(candidate).equals(Optional.of(false))) {
                return Optional.of(horse);
            }
        }
        return Optional.empty();
    }

    private void saddle(final VillagerResidentView farmer, final HorseTamingSnapshot horse, final long tick) {
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, farmer.actorId(), Optional.of(SADDLE)).succeeded()) {
            return;
        }
        this.release.accept(farmer.actorId());
        final var submitted = this.control.submitEntityInteraction(new EntityInteractionRequest(
            VillagerOwnership.PLUGIN_KEY, farmer.actorId(), EntityAction.USE_HELD_ITEM, Optional.of(horse.target())));
        if (submitted.value().isEmpty()) {
            this.resting.put(horse.target(), tick + REST_TICKS);
            this.logger.info(farmer.resident().identityName() + " could not saddle horse " + horse.target() + ": " + submitted.code() + ".");
            return;
        }
        this.attempt = new Attempt(farmer.actorId(), horse.target(), submitted.value().orElseThrow());
        this.logger.info(farmer.resident().identityName() + " puts a saddle on the village horse " + horse.target() + ".");
    }

    private void follow(final long tick, final VillagerResidentCapture capture, final boolean enabled, final Set<ActorId> busy,
        final Set<String> alarmed) {
        final Attempt current = this.attempt;
        final var view = capture.byActor(current.actor()).orElse(null);
        if (!enabled || view == null || !this.free(view, busy, alarmed)) {
            this.preempt(current.actor());
        }
        final var status = this.control.status(current.request()).value();
        if (status.isPresent() && (status.orElseThrow().state() == ControlState.QUEUED || status.orElseThrow().state() == ControlState.EXECUTING)) {
            return;
        }
        final Optional<Boolean> saddled = this.saddles.saddled(current.horse());
        this.logger.info("Saddling of horse " + current.horse() + " ended: status="
            + status.map(actual -> actual.state() + ":" + actual.detailCode()).orElse("unavailable")
            + " saddled=" + saddled.map(String::valueOf).orElse("unknown") + "; the horse's own saddle slot decides.");
        this.resting.put(current.horse(), tick + REST_TICKS);
        this.attempt = null;
    }

    /** Cancels the farmer's saddling request in Core when another owner needs it; the attempt ends at its terminal. */
    boolean preempt(final ActorId actor) {
        if (this.attempt == null || !this.attempt.actor().equals(actor)) {
            return false;
        }
        this.control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY, this.attempt.request());
        return true;
    }

    void stop() {
        if (this.attempt != null) {
            this.preempt(this.attempt.actor());
        }
        this.attempt = null;
        this.wishes.clear();
        this.nextCheck = 0L;
    }

    private boolean free(final VillagerResidentView view, final Set<ActorId> busy, final Set<String> alarmed) {
        return VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
            && view.position() != null && view.snapshot().bindingAvailable() && !busy.contains(view.actorId())
            && !alarmed.contains(view.villageKey()) && body(view).isPresent();
    }

    private static Optional<UUID> body(final VillagerResidentView view) {
        final var key = view.snapshot().providerKey();
        if (!key.namespace().equals(ActorProviderKey.PAPER_MANNEQUIN_NAMESPACE)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(key.value()));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }
}
