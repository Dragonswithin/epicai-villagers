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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * A travelling trader's chest trips at home, for {@link VillagerTravellingTraders}, which decides when a trader
 * loads and unloads and what follows.
 *
 * <p>{@link #transfer} asks Core for one container transfer of a {@link VillagerTraderTrip.Step} (a refusal is
 * asked again up to {@link VillagerTravellingTraders#CHEST_ATTEMPTS} times) and {@link #transferred} settles the
 * one under way: a withdrawal that moved its goods is added to what the trip carries, a trip ended by Core's pause
 * is asked again, a deposit cut short is worked out again up to {@link VillagerTravellingTraders#UNLOAD_ATTEMPTS}
 * times, and one Core never ended is cancelled there. {@link #unloading} turns a trip to unloading and queues what
 * goes into the village's first chest: everything the trader holds beyond what it carried of its own before the
 * trip. {@link #villageGoods} says what of the village's it still holds.</p>
 *
 * <p>It keeps no trips: all state is on the trip passed in, which it stores through {@code save}. It watches and
 * forgets transfer ends in {@link VillagerWorkOutcomes}. Each chest trip that moved its goods, was refused or ended
 * without them is logged. Server-thread only.</p>
 */
final class VillagerTraderLoads {
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final Logger logger;
    private final Consumer<VillagerTraderTrip> save;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for chest transfers and what a trader carries
     * @param outcomes chest transfer ends learned from Core events
     * @param catalog villages' chests
     * @param logger where chest trips are logged
     * @param save stores a trip whose load or phase changed
     */
    VillagerTraderLoads(
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final Logger logger,
        final Consumer<VillagerTraderTrip> save
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.save = Objects.requireNonNull(save, "save");
    }

    /** Settles the transfer under way; @return whether none is pending any more. */
    boolean transferred(final VillagerTraderTrip trip, final long currentTick, final boolean loading) {
        if (currentTick < trip.chestRetryTick) {
            return false;
        }
        if (trip.transfer == null) {
            return true;
        }
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(trip.transfer);
        if (outcome.isEmpty() && currentTick < trip.transferTick + (loading ? VillagerTravellingTraders.TRANSFER_TIMEOUT_TICKS : VillagerTravellingTraders.UNLOAD_TIMEOUT_TICKS)) {
            return false;
        }
        if (outcome.isEmpty()) {
            // Out of time with no end from Core: the chest trip is cancelled there, so the next one is not refused for it.
            VillagerCoreCancels.transfer(this.inventory, trip.transfer);
        }
        this.outcomes.forget(trip.transfer);
        trip.transfer = null;
        // What a chest trip moved is in the trader's hands this tick; the road waits a moment, so the body Core saves
        // for the road holds it (live 2026-11-11: a withdrawal of 64 logs completed in the second the road began, and
        // the trader arrived with 2; Core has the defect, this keeps the two apart meanwhile).
        trip.chestRetryTick = currentTick + VillagerTravellingTraders.SETTLE_TICKS;
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            // Each chest trip that moved its goods is logged, so what left and reached the home chest reads from the log.
            final VillagerVillageFeatureCatalog.Feature chest = trip.step.chest();
            this.logger.info("Trader " + trip.name + (loading ? " takes " : " puts ") + trip.step.item().value() + " x" + trip.step.amount()
                + (loading ? " from" : " into") + " the chest at " + chest.x() + "," + chest.y() + "," + chest.z() + ".");
            if (loading) {
                trip.carried.merge(trip.step.item(), trip.step.amount(), Integer::sum);
                this.save.accept(trip);
            }
        } else if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            final boolean paused = VillagerMutations.paused(code);
            final boolean again = paused || !loading && ++trip.unloadFailures <= VillagerTravellingTraders.UNLOAD_ATTEMPTS;
            if (paused) {
                // Core's walk to the chest met its pause for server pressure: the same trip is asked again, nothing is given up.
                trip.queue.addFirst(trip.step);
                trip.chestRetryTick = currentTick + VillagerTravellingTraders.CHEST_RETRY_TICKS;
            } else if (again) {
                // A deposit cut short, by a flight or a walk that failed: what it still holds is worked out and asked again.
                trip.unloadAgain = true;
                trip.chestRetryTick = currentTick + VillagerTravellingTraders.CHEST_RETRY_TICKS;
            }
            this.logger.info("Trader " + trip.name + "'s chest trip for " + trip.step.item().value() + " ended without it: "
                + code + (again ? "; asked again shortly." : "") + ".");
        }
        return true;
    }

    void transfer(
        final VillagerTraderTrip trip, final VillagerResidentView view, final VillagerTraderTrip.Step step, final ContainerTransferDirection direction, final long currentTick
    ) {
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, trip.actorId,
            VillagerWorldPositions.blockCenter(view.world(), step.chest().x(), step.chest().y(), step.chest().z()),
            direction, step.item(), step.amount(),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            // Core refuses while the trader's own earlier walk is still stopping; it is asked again shortly, a few
            // times, before the item is given up (live 2026-11-11: sent a second after a time change, a trader's only
            // chest trip was refused actor_navigation_active and it took the road with nothing loaded).
            if (!VillagerMutations.paused(submitted.code())) {
                trip.chestRefusals++;
            }
            final boolean again = trip.chestRefusals <= VillagerTravellingTraders.CHEST_ATTEMPTS;
            if (again) {
                trip.queue.addFirst(step);
                trip.chestRetryTick = currentTick + VillagerTravellingTraders.CHEST_RETRY_TICKS;
            }
            this.logger.info("Trader " + trip.name + "'s chest trip for " + step.item().value() + " was refused: " + submitted.code()
                + (again ? "; asked again shortly." : "; given up."));
            return;
        }
        trip.chestRefusals = 0;
        trip.step = step;
        trip.transfer = submitted.value().orElseThrow().value();
        trip.transferTick = currentTick;
        this.outcomes.watch(trip.transfer);
    }

    /**
     * Starts unloading at home: what it took and did not sell, what it bought and what it was paid with go into the
     * village's first chest; what it carried of its own before the trip it keeps.
     */
    void unloading(final VillagerTraderTrip trip, final long currentTick) {
        trip.phase = VillagerTraderTrip.Phase.UNLOADING;
        trip.queue.clear();
        final Map<ItemKey, Integer> carried = this.carried(trip.actorId);
        final Optional<VillagerVillageFeatureCatalog.Feature> chest = this.catalog.features(trip.home, VillagerVillageFeatureKind.STORAGE)
            .stream().findFirst();
        if (chest.isPresent()) {
            // What it loaded goes back first, then what it bought, then what it was paid with.
            final Map<ItemKey, Integer> unload = new LinkedHashMap<>();
            final List<ItemKey> order = new ArrayList<>(trip.carried.keySet());
            order.addAll(trip.wanted.keySet());
            if (trip.before != null) {
                // Everything it holds beyond what it carried before the trip is the village's: what it did not sell, what
                // it bought, and what its buyers paid it with. What it held of its own, a wanted kind included, it keeps.
                order.addAll(carried.keySet());
                order.forEach(item -> unload.putIfAbsent(item, Math.max(0, carried.getOrDefault(item, 0) - trip.before.getOrDefault(item, 0))));
            } else {
                // A trip stored before its own goods were kept with it: what was its own is not known, so of what it
                // loaded it puts back no more than it loaded, and of a wanted kind all it holds.
                order.forEach(item -> unload.putIfAbsent(item, Math.min(carried.getOrDefault(item, 0), trip.carried.getOrDefault(item, Integer.MAX_VALUE))));
            }
            unload.forEach((item, amount) -> {
                if (amount > 0) {
                    trip.queue.add(new VillagerTraderTrip.Step(chest.orElseThrow(), item, amount));
                }
            });
        }
        this.save.accept(trip);
    }

    /** What a trader holds of its village's goods: of what it loaded, what it has beyond what it carried before the trip. */
    Map<ItemKey, Integer> villageGoods(final VillagerTraderTrip trip) {
        final Map<ItemKey, Integer> carried = this.carried(trip.actorId);
        final Map<ItemKey, Integer> own = trip.before == null ? Map.of() : trip.before;
        final Map<ItemKey, Integer> goods = new LinkedHashMap<>();
        trip.carried.keySet().forEach(item -> {
            final int held = carried.getOrDefault(item, 0) - own.getOrDefault(item, 0);
            if (held > 0) {
                goods.put(item, held);
            }
        });
        return goods;
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }
}
