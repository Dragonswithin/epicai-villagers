package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Carries out one barricade step at a time through Core for the barricade owners, and settles it:
 * a {@code PLACE_BLOCK} of a block the resident carries, taken in hand first, or a {@code BREAK_BLOCK},
 * both with approach and with Core's {@code MutationConstraints} (a block read from the world may be a
 * player's). A break refused {@code actor_navigation_active} ends the resident's other work through
 * the host's release, keeps every other owner off it for {@link VillagerDoorBarricade#DOOR_FIRST_TICKS}
 * and is asked again after {@link VillagerDoorBarricade#DOOR_FIRST_RETRY_TICKS}; any other refusal waits
 * {@link VillagerDoorBarricade#RETRY_TICKS} and is said once a reason, not each time it is met again
 * ({@link VillagerBarricade#blockedSaid}); {@link #submit} tells its caller whether Core took the step. A completed break passes its original native drop identities to the breaker
 * ({@link VillagerBarricadeDrops}) and keeps it from storehouse trips for
 * {@link VillagerDoorBarricade#PICK_UP_TICKS}. The step's end comes from {@link VillagerWorkOutcomes}, and
 * one unended after {@link VillagerDoorBarricade#STEP_TIMEOUT_TICKS} is settled as failed. Which door and
 * which resident is the callers' choice ({@link VillagerDoorBarricade}, {@link VillagerHomeBarricades},
 * {@link VillagerLeftoverBarricades}). State lives in memory; server-thread only.
 */
final class VillagerBarricadeSteps {
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final Supplier<Instant> clock;
    private final Logger logger;
    /** Has each breaker pick its dropped barricade block up once the door it opens is open. */
    private final VillagerBarricadeDrops drops;
    /** Until when each resident whose unbarricade waited on a running walk is nobody else's. */
    private final Map<ActorId, Long> doorFirst = new HashMap<>();
    /** Until when each resident that broke a barricade block is left to pick the drop up. */
    private final Map<ActorId, Long> pickingUp = new HashMap<>();
    private Consumer<ActorId> release = actorId -> { };

    /**
     * @param worldActions Core's world actions, for the place and break
     * @param inventory Core's inventory, for the block in hand and what a resident carries
     * @param outcomes step and pickup ends learned from Core events
     * @param clock wall clock, for the authorization's expiry
     * @param logger where refusals and the opening of a door found shut are said
     */
    VillagerBarricadeSteps(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.drops = new VillagerBarricadeDrops(inventory, outcomes, logger);
        this.ledger = new VillagerBarricadeLedger();
    }

    /** @param release ends every other owner's work with a resident, so its unbarricade is the next thing Core takes */
    void releaseBeforeOpening(final Consumer<ActorId> release) {
        this.release = Objects.requireNonNull(release, "release");
    }

    /** Lets go of the residents whose time kept free for an unbarricade has run out; first in each pass. */
    void forgetDoorFirst(final long currentTick) {
        this.doorFirst.values().removeIf(until -> until <= currentTick);
    }

    /**
     * Submits and follows the breakers' pickups.
     *
     * @param currentTick server tick
     * @param breaking residents with a step under way or a door still to open, whose pickup waits
     * @param unavailable residents whose emergency or other hold takes priority
     */
    void tickDrops(final long currentTick, final Set<ActorId> breaking, final Set<ActorId> unavailable,
                   final VillagerResidentCapture capture) {
        this.drops.tick(currentTick, breaking, unavailable, capture);
    }

    /** Native drops an opener is still responsible for recovering. */
    Set<UUID> reservedItems() {
        return this.drops.reservedItems();
    }

    /** @return residents picking their drops up, and those kept free for an unbarricade a running walk held up */
    Set<ActorId> activeActorIds() {
        final Set<ActorId> driven = new java.util.HashSet<>(this.drops.activeActorIds());
        driven.addAll(this.doorFirst.keySet());
        return Set.copyOf(driven);
    }

    /**
     * Residents that broke a barricade block within {@link VillagerDoorBarricade#PICK_UP_TICKS}.
     *
     * @param currentTick server tick
     * @return residents to leave to pick their dropped blocks up
     */
    Set<ActorId> pickingUp(final long currentTick) {
        this.pickingUp.values().removeIf(until -> until <= currentTick);
        return Set.copyOf(this.pickingUp.keySet());
    }

    /** Stops following a record's step; one already submitted finishes in Core. */
    void forget(final VillagerBarricade barricade) {
        if (barricade.pending != null) {
            this.outcomes.forget(barricade.pending);
        }
    }

    /** Forgets every pickup and every resident kept for a door. */
    void stop() {
        this.doorFirst.clear();
        this.drops.stop();
        this.pickingUp.clear();
    }

    /** @return whether Core took the step; a step not taken has set the record's {@code retryTick} */
    boolean submit(
        final VillagerBarricade barricade,
        final VillagerResidentView actor,
        final World world,
        final int[] cell,
        final WorldActionKind kind,
        final Optional<ItemKey> item,
        final String expected,
        final long currentTick
    ) {
        barricade.pendingWorld = world.getUID();
        final String what = actor.resident().identityName() + (kind == WorldActionKind.PLACE_BLOCK ? " barricades" : " unbarricades")
            + " the door at " + cell[0] + "," + cell[1] + "," + cell[2];
        if (this.churn != null && !this.churn.mayChange(world.getUID(), cell[0], cell[1], cell[2],
            kind == WorldActionKind.PLACE_BLOCK ? VillagerCellChurn.Change.BUILT : VillagerCellChurn.Change.BROKEN,
            actor.resident().identityName(), currentTick)) {
            barricade.retryTick = currentTick + VillagerCellChurn.WINDOW_TICKS;
            return false;
        }
        if (item.isPresent() && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, actor.actorId(), item).succeeded()) {
            this.sayRefused(barricade, what, "could not take " + item.orElseThrow().value() + " in hand");
            barricade.retryTick = currentTick + VillagerDoorBarricade.RETRY_TICKS;
            return false;
        }
        final var action = new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), actor.actorId(), kind,
            VillagerWorldPositions.blockCenter(world, cell[0], cell[1], cell[2]), item, expected,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, actor.resident().owner().ownerKey(), Set.of(kind),
                VillagerDoorBarricade.PURPOSE, this.clock.get().plus(VillagerDoorBarricade.AUTHORIZATION_LIFETIME)),
            constraints(barricade, cell, kind, expected), true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        );
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(
            kind == WorldActionKind.BREAK_BLOCK ? action.withTrackedBreakDrops() : action);
        if (submitted.value().isEmpty() && kind == WorldActionKind.BREAK_BLOCK && VillagerDoorBarricade.NAVIGATION_ACTIVE.equals(submitted.code())) {
            // A walk of another owner's still runs: the door comes first, so that walk is ended and nobody asks another.
            if (this.doorFirst.put(actor.actorId(), currentTick + VillagerDoorBarricade.DOOR_FIRST_TICKS) == null) {
                this.logger.info(what + " waits on a walk still running; that walk is ended and the door comes first.");
            }
            this.release.accept(actor.actorId());
            barricade.retryTick = currentTick + VillagerDoorBarricade.DOOR_FIRST_RETRY_TICKS;
            barricade.lastCode = submitted.code();
            return false;
        }
        if (submitted.value().isEmpty()) {
            this.sayRefused(barricade, what, submitted.code());
            barricade.retryTick = currentTick + VillagerDoorBarricade.RETRY_TICKS;
            if (!VillagerMutations.paused(submitted.code())) {
                barricade.failures++;
            }
            barricade.lastCode = submitted.code();
            return false;
        }
        barricade.pending = submitted.value().orElseThrow().value();
        barricade.pendingCell = cell;
        barricade.blockedSaid = null;
        if (kind == WorldActionKind.BREAK_BLOCK) {
            // Being opened: the sweep leaves it to this step, whose end takes it off the record.
            this.ledger.opening(world.getUID(), cell);
        }
        barricade.actor = actor.actorId();
        barricade.actorName = actor.resident().identityName();
        barricade.stepTick = currentTick;
        this.outcomes.watch(barricade.pending);
        // A door found shut from the world, with no record of who shut it, is opened in plain sight of the log
        // (live 2026-11-11: two blocks were gone from a doorway and no line said who broke them).
        (barricade.fromWorld && kind == WorldActionKind.BREAK_BLOCK && this.logger instanceof VillagerActivityLogger
            && this.logger.getParent() != null ? this.logger.getParent() : this.logger).info(what + " (request "
            + barricade.pending + ").");
        return true;
    }

    /**
     * Says a refused step once a reason: the same refusal met again at the next try is not said again (live 2026-11-29 on
     * the test server: "Faye barricades the door at 794,68,560 refused: target_obstructed" 66 times, every ten seconds, on six nights).
     */
    private void sayRefused(final VillagerBarricade barricade, final String what, final String reason) {
        if (!reason.equals(barricade.blockedSaid)) {
            barricade.blockedSaid = reason;
            this.logger.info(what + " refused: " + reason + ".");
        }
    }

    /**
     * A break of a block this record did not place itself leaves a player's block alone
     * ({@code naturalBlocksOnly}, Core API 2.105: {@code player_placed}, or
     * {@code block_provenance_unknown} when Core cannot judge yet).
     */
    private static ai.epic.core.api.world.MutationConstraints constraints(
        final VillagerBarricade barricade, final int[] cell, final WorldActionKind kind, final String expected
    ) {
        // A cell the ledger holds is the village's own block whatever the record's origin: no provenance is asked of it.
        return barricade.fromWorld && !barricade.recorded.contains(VillagerBarricade.index(cell))
            ? VillagerMutations.forAction(kind, expected) : VillagerMutations.forOwnPlacement(kind, expected);
    }

    /** Settles the pending request once it ends or outlives its deadline; @return whether it is over. */
    boolean ended(final VillagerBarricade barricade, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(barricade.pending);
        if (outcome.isEmpty() && currentTick < barricade.stepTick + VillagerDoorBarricade.STEP_TIMEOUT_TICKS) {
            return false;
        }
        if (outcome.isEmpty()) {
            // Past the step's time with no end from Core: it is ended in Core too, so the next step finds no request of its
            // own still running (live 2026-11-15, 21:26 to 21:27: Graham's break was given up at 60 s while Core still
            // walked him to it, and the retry was refused navigation_active by that very walk).
            VillagerCoreCancels.worldAction(this.worldActions, barricade.pending);
        }
        this.outcomes.forget(barricade.pending);
        if (barricade.pendingCell != null && barricade.pendingWorld != null) {
            this.ledger.opened(barricade.pendingWorld, barricade.pendingCell);
        }
        if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            barricade.lastCode = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            if (VillagerMutations.notYet(barricade.lastCode)) {
                // Core could not judge whose block it is yet, or had paused for server pressure: no failure, tried again later.
                barricade.retryTick = currentTick + VillagerDoorBarricade.RETRY_TICKS;
            } else {
                barricade.failures++;
            }
        }
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            barricade.lastBroke = barricade.placing == null;
            if (barricade.placing != null) {
                barricade.placed.put(VillagerBarricade.index(barricade.pendingCell), barricade.placing);
                if (barricade.pendingWorld != null) {
                    this.ledger.placed(barricade.pendingWorld, barricade.pendingCell, barricade.placing);
                }
            } else {
                final String broken = barricade.placed.remove(VillagerBarricade.index(barricade.pendingCell));
                if (barricade.pendingWorld != null) {
                    this.ledger.removed(barricade.pendingWorld, barricade.pendingCell);
                }
                this.pickingUp.put(barricade.actor, currentTick + VillagerDoorBarricade.PICK_UP_TICKS);
                if (broken != null && barricade.pendingWorld != null) {
                    final int[] cell = barricade.pendingCell;
                    final var yield = VillagerBreakYield.read(this.worldActions, new WorldActionRequestId(barricade.pending),
                        barricade.actor, barricade.pendingWorld, cell[0], cell[1], cell[2]);
                    for (final var drop : yield) {
                        if (VillagerDoorBarricade.BLOCKS.contains(drop.stack().item())) {
                            this.drops.broke(barricade.actor, barricade.actorName, drop, VillagerBarricade.index(cell), currentTick);
                        }
                    }
                }
            }
        }
        barricade.pending = null;
        barricade.placing = null;
        return true;
    }

    /** @return what residents placed in doors and have not broken */
    VillagerBarricadeLedger ledger() {
        return this.ledger;
    }

    private VillagerCellChurn churn;

    /** @param cells the cells the village builds and breaks ({@link VillagerCellChurn}) */
    void churn(final VillagerCellChurn cells) {
        this.churn = cells;
    }

    private final VillagerBarricadeLedger ledger;

    Optional<ItemKey> carried(final ActorId actorId) {
        final Map<ItemKey, Integer> counts = this.inventory.snapshot(actorId).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return VillagerDoorBarricade.BLOCKS.stream().filter(item -> counts.getOrDefault(item, 0) > 0).findFirst();
    }
}
