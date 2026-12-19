package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Has a hill farmer store the harvest it carries when its stay at home begins (Minds, 2026-11-13: storing is part
 * of being at home). {@link VillagerHillErrands} puts a hill farmer's deposit off while it is at its field, so a
 * harvest whose last farm session ended before evening came home in its pockets, and the village's chests went
 * without it overnight and, with the next morning's round only taking, for another day.
 *
 * <p>Once per stay at home ({@link VillagerHillErrands#atHomeSince}; a stay begins when the farmer comes up to its
 * chests' height awake or on its walk home, fetched home by day or at evening), a farmer nobody else drives, in a
 * village with no alarm up, that carries crop surplus ({@link VillagerFarmProduce#surplus}: produce above its seed
 * and wheat reserves) puts it into the storage chest nearest it, one Core container transfer an item kind. It is
 * already beside the chests, so no trip and no climb is added, and any surplus is stored, not only a walk's worth.
 * A farmer with nothing to store is looked at once and left. While it stores, it is in {@link #activeActorIds}:
 * the host keeps the storehouse, its round's other half, and the walk to bed off it until the last transfer ends,
 * and the round's time limit runs on meanwhile.</p>
 *
 * <p>A transfer Core refuses is asked again every {@link #CHECK_PERIOD_TICKS}, up to {@link #ATTEMPTS} times for
 * the stay (a refusal for Core's pause costs no try); one that ends without its goods, or runs
 * {@link #TRANSFER_TIMEOUT_TICKS} with no end and is then cancelled in Core, ends the storing for this stay with what
 * is left still carried, to be stored at the next stay or by a farm session. A conversation hold may
 * {@link #preempt} it, which cancels the transfer; the stay then counts as tried. Each kind stored and each storing
 * given up is logged. Memory only: a restart looks at every farmer at home anew. Server-thread only.</p>
 */
final class VillagerHillHarvestStore {
    static final long CHECK_PERIOD_TICKS = 40L;
    /** How long one deposit is followed, in ticks; the farmer stands in its village. */
    static final long TRANSFER_TIMEOUT_TICKS = 600L;
    /** Refused transfers a stay may see before its storing is given up. */
    static final int ATTEMPTS = 5;

    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final Consumer<ActorId> release;
    private final Logger logger;
    /** The stay each farmer was last looked at for, by the tick the stay began. */
    private final Map<ActorId, Long> lookedAt = new HashMap<>();
    private final Map<ActorId, Storing> storing = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for what a farmer carries and the transfers
     * @param outcomes transfer ends learned from Core events
     * @param catalog villages' storage chests
     * @param release ends a farmer's walk home or stroll before a transfer walks it to the chest
     * @param logger the residents' activity log
     */
    VillagerHillHarvestStore(
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final Consumer<ActorId> release,
        final Logger logger
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.release = Objects.requireNonNull(release, "release");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Ends finished transfers, asks the next, and once a check is due begins storing for farmers whose stay began.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param atHomeSince hill farmers at home with the tick their stay began
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Map<ActorId, Long> atHomeSince,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            return;
        }
        for (Map.Entry<ActorId, Storing> entry : Map.copyOf(this.storing).entrySet()) {
            this.advance(entry.getKey(), entry.getValue(), capture, currentTick);
        }
        this.lookedAt.keySet().removeIf(actorId -> !atHomeSince.containsKey(actorId) && !this.storing.containsKey(actorId));
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (Map.Entry<ActorId, Long> stay : atHomeSince.entrySet()) {
            final ActorId actorId = stay.getKey();
            final Optional<VillagerResidentView> view = capture.byActor(actorId);
            if (stay.getValue().equals(this.lookedAt.get(actorId)) || this.storing.containsKey(actorId) || busy.contains(actorId)
                || view.isEmpty() || view.orElseThrow().position() == null || alarmed.contains(view.orElseThrow().villageKey())) {
                continue;
            }
            final Optional<InventorySnapshot> carried = this.inventory.snapshot(actorId).value();
            if (carried.isEmpty()) {
                // No body to read yet: looked at again at the next check.
                continue;
            }
            this.lookedAt.put(actorId, stay.getValue());
            final Map<ItemKey, Integer> surplus = VillagerFarmProduce.surplus(carried.orElseThrow().aggregateCounts());
            final Optional<VillagerVillageFeatureCatalog.Feature> chest = surplus.isEmpty() ? Optional.empty()
                : this.catalog.nearest(view.orElseThrow().villageKey(), VillagerVillageFeatureKind.STORAGE, view.orElseThrow().position());
            if (chest.isEmpty()) {
                continue;
            }
            final Storing begun = new Storing(chest.orElseThrow(), new ArrayDeque<>(surplus.entrySet()));
            this.storing.put(actorId, begun);
            this.logger.info(view.orElseThrow().resident().identityName() + " is home with its harvest and stores "
                + surplus.values().stream().mapToInt(Integer::intValue).sum() + " items of it before anything else.");
            this.release.accept(actorId);
            this.advance(actorId, begun, capture, currentTick);
        }
    }

    /** @return farmers storing their harvest now, whom no other owner is to walk */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.storing.keySet());
    }

    /**
     * Cuts a farmer's storing short because a conversation hold has it.
     *
     * @return whether a storing was ended; false when it had none or its transfer could not be stopped now
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        final Storing found = this.storing.get(actorId);
        if (found == null) {
            return false;
        }
        if (found.request != null) {
            if (this.outcomes.outcome(found.request).isPresent() || !VillagerCoreCancels.transfer(this.inventory, found.request)) {
                return false;
            }
            this.outcomes.forget(found.request);
        }
        this.storing.remove(actorId);
        this.logger.info("A hill farmer's storing of its harvest is cut short: another owner has it.");
        return true;
    }

    /** Forgets every storing and every stay looked at; a transfer already asked finishes in Core. */
    void stop() {
        this.storing.values().stream().filter(found -> found.request != null).forEach(found -> this.outcomes.forget(found.request));
        this.storing.clear();
        this.lookedAt.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private void advance(final ActorId actorId, final Storing found, final VillagerResidentCapture capture, final long currentTick) {
        final Optional<VillagerResidentView> view = capture.byActor(actorId);
        if (view.isEmpty()) {
            if (found.request != null) {
                this.outcomes.forget(found.request);
            }
            this.storing.remove(actorId);
            return;
        }
        final String name = view.orElseThrow().resident().identityName();
        if (found.request != null) {
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(found.request);
            if (outcome.isEmpty() && currentTick < found.askedTick + TRANSFER_TIMEOUT_TICKS) {
                return;
            }
            if (outcome.isEmpty()) {
                VillagerCoreCancels.transfer(this.inventory, found.request);
            }
            this.outcomes.forget(found.request);
            found.request = null;
            if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                this.storing.remove(actorId);
                this.logger.info(name + " could not store its " + found.item.getKey().value() + ": "
                    + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + "; it keeps what is left of its harvest for now.");
                return;
            }
            this.logger.info(name + " stores " + found.item.getKey().value() + " x" + found.item.getValue() + " in the chest at "
                + found.chest.x() + "," + found.chest.y() + "," + found.chest.z() + ".");
            found.item = null;
        }
        if (currentTick < found.retryTick) {
            return;
        }
        if (found.item == null) {
            found.item = found.queue.poll();
        }
        if (found.item == null) {
            this.storing.remove(actorId);
            return;
        }
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, actorId,
            VillagerWorldPositions.blockCenter(view.orElseThrow().world(), found.chest.x(), found.chest.y(), found.chest.z()),
            ContainerTransferDirection.DEPOSIT, found.item.getKey(), found.item.getValue(),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            if (!VillagerMutations.paused(submitted.code()) && ++found.refusals >= ATTEMPTS) {
                this.storing.remove(actorId);
                this.logger.info(name + "'s storing of its harvest was refused " + ATTEMPTS + " times, last " + submitted.code()
                    + "; it keeps its harvest for now.");
                return;
            }
            found.retryTick = currentTick + CHECK_PERIOD_TICKS;
            return;
        }
        found.request = submitted.value().orElseThrow().value();
        found.askedTick = currentTick;
        this.outcomes.watch(found.request);
    }

    /** One farmer's storing: the chest, the kinds still to store, and the transfer under way. */
    private static final class Storing {
        private final VillagerVillageFeatureCatalog.Feature chest;
        private final Deque<Map.Entry<ItemKey, Integer>> queue;
        private Map.Entry<ItemKey, Integer> item;
        private UUID request;
        private long askedTick;
        private long retryTick = Long.MIN_VALUE;
        private int refusals;

        private Storing(final VillagerVillageFeatureCatalog.Feature chest, final Deque<Map.Entry<ItemKey, Integer>> queue) {
            this.chest = chest;
            this.queue = queue;
        }
    }
}
