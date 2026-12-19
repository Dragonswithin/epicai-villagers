package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.world.TreeService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Collects exact native decay seeds for a completed cut and its original forester.
 * Server-thread calls use Core's current boot evidence and physical pickup receipts. Work
 * waits between observations, cancels on owner suspension and never credits seeds itself.
 * Lost pickup evidence ends collection for the original cut. Restart leaves Core's
 * sources unavailable and does not recreate a seed or retry an uncertain pickup.
 */
final class VillagerForestSeeds {
    private static final long SCAN_INTERVAL = 40;
    private static final long OBSERVE_TICKS = 6_000;
    private final TreeService trees;
    private final InventoryService inventory;
    private final Logger logger;
    private java.util.function.BiConsumer<UUID, ai.epic.core.api.inventory.PickupReceipt> collected = (task, receipt) -> {};
    private final Map<UUID, Search> searches = new HashMap<>();

    /** Owns one cut's original observation window and any in-flight native request. */
    private static final class Search {
        final long until;
        final Set<UUID> attempted = new HashSet<>();
        final Set<UUID> settling = new HashSet<>();
        long next;
        PickupRequest request;
        PickupRequestId id;

        Search(long tick) {
            until = tick + OBSERVE_TICKS;
        }
    }

    VillagerForestSeeds(TreeService trees, InventoryService inventory, Logger logger) {
        this.trees = trees;
        this.inventory = inventory;
        this.logger = logger;
    }

    void onCollected(java.util.function.BiConsumer<UUID, ai.epic.core.api.inventory.PickupReceipt> observer) {
        collected = java.util.Objects.requireNonNull(observer);
    }

    void completed(VillagerTreeFellingIntent intent, long tick) {
        if (intent.replant().item().isPresent() && !intent.replant().positions().isEmpty()) {
            searches.putIfAbsent(intent.task(), new Search(tick));
        }
    }

    /** Polls an admitted seed pickup before the same actor can move on to another job. */
    boolean poll(UUID task, long tick, boolean allowed) {
        var search = searches.get(task);
        if (search == null) return false;
        if (search.id == null) {
            if (tick >= search.until) searches.remove(task);
            return false;
        }
        var read = allowed && tick < search.until ? inventory.pickupStatus(search.id)
            : inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, search.id);
        if (read.value().isEmpty() && read.outcome() != ApiOutcome.NOT_FOUND) read = inventory.pickupStatus(search.id);
        if (read.value().isEmpty()) {
            if (read.outcome() != ApiOutcome.NOT_FOUND) return true;
            searches.remove(task);
            return false;
        }
        var status = read.value().orElseThrow();
        if (!status.requestId().equals(search.id) || !status.actorId().equals(search.request.actorId())) {
            searches.remove(task);
            return false;
        }
        if (status.state() == PickupState.COMPLETED) {
            var receipt = inventory.pickupReceipt(search.id).value()
                .filter(value -> value.requestId().equals(search.id) && value.actorId().equals(search.request.actorId())
                    && search.request.exactItemEntity().filter(value.itemEntity()::equals).isPresent()
                    && search.request.preferredItem().filter(value.item().key()::equals).isPresent()
                    && value.item().amount() <= search.request.maximumAmount());
            if (receipt.isEmpty()) {
                searches.remove(task);
                return false;
            }
            collected.accept(task, receipt.orElseThrow());
            logger.info("Forester decay seed task=" + task + " pickup=" + search.id.value()
                + " entity=" + receipt.orElseThrow().itemEntity() + " amount=" + receipt.orElseThrow().item().amount());
        } else if (status.state() != PickupState.FAILED && status.state() != PickupState.CANCELLED) {
            return true;
        }
        search.id = null;
        search.request = null;
        if (tick >= search.until) searches.remove(task);
        return false;
    }

    /** Requests only the missing quantity of the original seed bill from one observed entity. */
    boolean find(VillagerTreeFellingIntent intent, long tick, int planted) {
        var search = searches.get(intent.task());
        if (search == null || tick < search.next || tick >= search.until) return false;
        search.next = tick + SCAN_INTERVAL;
        var snapshot = inventory.snapshot(intent.actor()).value().filter(view -> view.detailsComplete());
        if (snapshot.isEmpty()) return false;
        var seed = intent.replant().item().orElseThrow();
        int missing = intent.replant().positions().size() - planted
            - snapshot.orElseThrow().aggregateCounts().getOrDefault(seed, 0);
        if (missing <= 0) return false;
        var matches = trees.leafDrops(VillagerOwnership.PLUGIN_KEY, intent.request().requestId(), seed);
        if (matches.value().isEmpty()) return false;
        for (var drop : matches.value().orElseThrow()) {
            if (!drop.item().equals(seed) || search.attempted.contains(drop.entityId())) continue;
            var request = new PickupRequest(VillagerOwnership.PLUGIN_KEY, intent.actor(), Optional.of(drop.entityId()),
                Optional.of(seed), 32, Math.min(missing, drop.amount()), Optional.empty(), Optional.empty())
                .withLeafDecayCut(intent.request().requestId());
            var accepted = inventory.submitPickup(request);
            if (!accepted.code().equals("item_not_at_a_standing_place") || !search.settling.add(drop.entityId())) {
                search.attempted.add(drop.entityId());
            }
            if (accepted.value().isPresent()) {
                search.request = request;
                search.id = accepted.value().orElseThrow();
                return true;
            }
            if (accepted.outcome() == ApiOutcome.UNAVAILABLE) break;
        }
        return false;
    }
}
