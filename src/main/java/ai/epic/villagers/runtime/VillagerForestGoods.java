package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.world.*;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
import java.util.logging.Logger;

/** Physical collection/storage after an exact native result. Drops are ground entities, never stock credits.
 * The server-thread owner correlates original drop IDs with pickup admissions and terminal receipts.
 * A job lasts for Core's drop window, {@link #DROP_WINDOW_TICKS} from the pass that first brought its receipt.
 * While another owner has the forester, the job's request in flight is cancelled and the job waits: it goes on,
 * with the drop or deposit that was cancelled, when the forester is free again inside the window, and ends when
 * the window passes first. An exact drop refused before admission for standing geometry is asked again after one
 * settling interval and then every {@link #DROP_RETRY_TICKS} while the window lasts; the forester stays by it
 * meanwhile, and the refusal is logged once for each drop.
 * {@link #finished} tells {@link VillagerForestWorkCoordinator} that a job has ended, so it can close the record.
 * Usual inventory request lifecycles are volatile: lost evidence stops this job, without refund/reissue.
 * A restart can only discover an exact still-existing ground entity again; it cannot manufacture its item. */
final class VillagerForestGoods {
    static final int LOG_RESERVE = 4;
    static final int SEED_RESERVE = 16;
    static final int DEPOSIT_THRESHOLD = 16;
    static final long DROP_SETTLE_TICKS = 20L;
    /** How long after a felling its drops can still be asked for by their original entity: Core keeps a verified tree
     * drop apart from other loot for its first 1,200 ticks, a span it set to match this owner's pickup deadline. */
    static final long DROP_WINDOW_TICKS = 1_200L;
    /** The spacing of the later attempts at a drop that lies where no body can stand. */
    static final long DROP_RETRY_TICKS = 100L;
    private final InventoryService inventory;
    private final VillagerVillageFeatureCatalog catalog;
    private final Logger logger;
    private final Map<UUID, Job> jobs = new HashMap<>();

    private static final class Job {
        final VillagerTreeFellingIntent intent;
        final Deque<TreeFellingCellReceipt.Drop> drops = new ArrayDeque<>();
        final Deque<TreeFellingCellReceipt.Drop> settling = new ArrayDeque<>();
        final Deque<ItemKey> deposits = new ArrayDeque<>();
        final Set<UUID> unstandable = new HashSet<>();
        final long window;
        PickupRequestId pickup;
        PickupRequest pickupRequest;
        TreeFellingCellReceipt.Drop pickupDrop;
        ContainerTransferRequestId transfer;
        ContainerTransferRequest transferRequest;
        VillagerVillageFeatureCatalog.Feature chest;
        boolean stopped, waited, finished, storageChosen, retryingSettledDrops;
        int chestTries;
        long deadline, settleAfter;
        Job(VillagerTreeFellingIntent intent, TreeFellingReceipt receipt, long window) {
            this.intent = intent;
            this.window = window;
            final Set<UUID> seen = new HashSet<>();
            receipt.cells().stream().map(TreeFellingCellReceipt::outcome).flatMap(Optional::stream)
                .map(TreeFellingCellReceipt.Outcome::nativeBreak).flatMap(Optional::stream)
                .flatMap(result -> result.drops().stream())
                .filter(drop -> drop.added() == TreeFellingCellReceipt.Added.ADDED && drop.item().isPresent())
                .filter(drop -> seen.add(drop.entityId())).forEach(this.drops::addLast);
        }
    }

    VillagerForestGoods(InventoryService inventory, VillagerVillageFeatureCatalog catalog, Logger logger) {
        this.inventory = inventory;
        this.catalog = catalog;
        this.logger = logger;
    }

    boolean tick(VillagerTreeFellingIntent intent, TreeFellingReceipt receipt,
                 VillagerResidentView view, boolean allowed, long tick) {
        var job = this.jobs.get(intent.task());
        if (job == null) {
            // The window runs from the felling's end, whether or not its forester is free for the drops yet.
            job = new Job(intent, receipt, tick + DROP_WINDOW_TICKS);
            this.jobs.put(intent.task(), job);
        }
        job.stopped = !allowed;
        return advance(job, view, tick);
    }

    /** @return whether the felling's job has ended: collected, stored, given up, or past its window */
    boolean finished(UUID task) {
        var job = this.jobs.get(task);
        return job != null && job.finished;
    }

    /** Drops an ended job once its record is closed; the coordinator asks nothing more for that felling. */
    void forget(UUID task) {
        this.jobs.remove(task);
    }

    boolean stop(UUID task, long tick) {
        var job = this.jobs.get(task);
        if (job == null) { return false; }
        job.stopped = true;
        return advance(job, null, tick);
    }

    private boolean advance(Job job, VillagerResidentView view, long tick) {
        if (job.finished) { return false; }
        try {
            boolean cancel = job.stopped || tick >= job.deadline;
            if (job.pickup != null) {
                var read = cancel ? this.inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, job.pickup)
                    : this.inventory.pickupStatus(job.pickup);
                if (cancel && read.value().isEmpty()) { read = this.inventory.pickupStatus(job.pickup); }
                if (read.value().isEmpty()) { return unknown(job); }
                var status = read.value().orElseThrow();
                if (!status.requestId().equals(job.pickup) || !status.actorId().equals(job.intent.actor())) { return unknown(job); }
                switch (status.state()) {
                    case COMPLETED -> {
                        var receipt = this.inventory.pickupReceipt(job.pickup).value();
                        if (receipt.isEmpty() || !receipt.orElseThrow().requestId().equals(job.pickup)
                            || !receipt.orElseThrow().actorId().equals(job.intent.actor())
                            || !receipt.orElseThrow().itemEntity().equals(job.pickupRequest.exactItemEntity().orElseThrow())
                            || !job.pickupRequest.preferredItem().filter(receipt.orElseThrow().item().key()::equals).isPresent()
                            || receipt.orElseThrow().item().amount() > job.pickupRequest.maximumAmount()) { return unknown(job); }
                        var picked = receipt.orElseThrow();
                        this.logger.info(pickupEvidence(job) + " outcome=COMPLETED amount=" + picked.item().amount());
                    }
                    case FAILED, CANCELLED -> {
                        this.logger.info(pickupEvidence(job)
                            + " outcome=" + status.state() + " code=" + status.detailCode());
                        // Cancelled for another owner, the walk took nothing: the exact drop is asked for again on going on.
                        if (job.stopped && status.state() == PickupState.CANCELLED) { job.drops.addFirst(job.pickupDrop); }
                    }
                    default -> { return true; }
                }
                job.pickup = null;
            }
            if (job.transfer != null) {
                var read = cancel ? this.inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, job.transfer)
                    : this.inventory.containerTransferStatus(job.transfer);
                if (cancel && read.value().isEmpty()) { read = this.inventory.containerTransferStatus(job.transfer); }
                if (read.value().isEmpty()) { return unknown(job); }
                var status = read.value().orElseThrow();
                if (!status.requestId().equals(job.transfer) || !status.actorId().equals(job.intent.actor())) { return unknown(job); }
                switch (status.state()) {
                    case COMPLETED -> {
                        var receipt = this.inventory.containerTransferReceipt(job.transfer).value();
                        if (receipt.isEmpty() || !receipt.orElseThrow().requestId().equals(job.transfer)
                            || !receipt.orElseThrow().actorId().equals(job.intent.actor())
                            || receipt.orElseThrow().direction() != ContainerTransferDirection.DEPOSIT
                            || !receipt.orElseThrow().containerId().equals(status.containerId())
                            || !receipt.orElseThrow().moved().key().equals(job.transferRequest.item())
                            || status.movedAmount() > job.transferRequest.amount()) { return unknown(job); }
                        this.logger.info("Forester native deposit " + receipt.orElseThrow().receiptId()
                            + " completed; actual moved=" + status.movedAmount() + ", no inferred output credit.");
                    }
                    case FAILED -> {
                        if (!job.stopped && job.chest != null) {
                            this.catalog.unreachable(job.chest);
                            job.chest = null;
                            job.deposits.addFirst(job.transferRequest.item());
                        } else if (job.stopped) {
                            // Cancelled for another owner, not refused by the chest: the same deposit is asked again.
                            job.deposits.addFirst(job.transferRequest.item());
                        }
                    }
                    default -> { return true; }
                }
                job.transfer = null;
            }
            if (job.stopped || view == null || (job.waited && tick >= job.window)) {
                // Live 2026-11-29 on the test server: "Forester pickup ... outcome=ADMITTED" at 22:00:20 and "outcome=CANCELLED" a
                // second later, when its forester was no longer free for forest work; the job ended there and no log of
                // that tree was collected. The job now waits for its forester, and ends only when the drop window has
                // passed while it waited. A job that never waited past the window goes on through its drops as before.
                if (tick >= job.window) { job.finished = true; }
                job.waited = true;
                return false;
            }
            job.waited = false;
            if (job.drops.isEmpty() && !job.settling.isEmpty()) {
                if (tick < job.window && tick < job.settleAfter) return true;
                if (tick < job.window) {
                    job.retryingSettledDrops = true;
                    job.drops.addAll(job.settling);
                } else {
                    this.logger.info("Forester pickup task=" + job.intent.task() + " left " + job.settling.size()
                        + " drop(s) refused item_not_at_a_standing_place: the drop window has passed.");
                }
                job.settling.clear();
            }
            while (!job.drops.isEmpty()) {
                var drop = job.drops.removeFirst();
                var request = new PickupRequest(VillagerOwnership.PLUGIN_KEY, job.intent.actor(),
                    Optional.of(drop.entityId()), Optional.of(drop.item().orElseThrow().key()),
                    32.0, drop.item().orElseThrow().amount(), Optional.empty(), Optional.empty());
                var admitted = this.inventory.submitPickup(request);
                if (admitted.value().isPresent()) {
                    job.pickup = admitted.value().orElseThrow();
                    job.pickupRequest = request;
                    job.pickupDrop = drop;
                    job.deadline = tick + 1_200L;
                    this.logger.info(pickupEvidence(job) + " outcome=ADMITTED");
                    return true;
                }
                // Live 2026-11-29 on the test server: four drops at 893/68/612 were refused item_not_at_a_standing_place twice within a
                // second and left; none was collected. Such a drop is asked for again, spaced out, while the drop window
                // lasts, and its refusal is said once.
                final boolean unstandable = "item_not_at_a_standing_place".equals(admitted.code());
                if (!unstandable || job.unstandable.add(drop.entityId())) this.logger.info("Forester pickup task=" + job.intent.task() + " drop=" + drop.entityId()
                    + " outcome=REFUSED code=" + admitted.code());
                if (unstandable && tick < job.window) {
                    job.settling.addLast(drop);
                    job.settleAfter = tick + (job.retryingSettledDrops ? DROP_RETRY_TICKS : DROP_SETTLE_TICKS);
                }
            }
            if (!job.settling.isEmpty()) return true;
            var carried = this.inventory.snapshot(job.intent.actor()).value();
            if (carried.isEmpty() || !carried.orElseThrow().detailsComplete()) { return unknown(job); }
            var surplus = surplus(carried.orElseThrow().aggregateCounts());
            if (!job.storageChosen) {
                job.storageChosen = true;
                int logs = surplus.entrySet().stream().filter(e -> VillagerTreeBaseSurvey.log(e.getKey().value()))
                    .mapToInt(Map.Entry::getValue).sum();
                if (logs < DEPOSIT_THRESHOLD) { job.finished = true; return false; }
                job.deposits.addAll(surplus.keySet());
            }
            while (!job.deposits.isEmpty()) {
                if (job.chest == null) {
                    if (job.chestTries++ >= 3) { job.finished = true; return false; }
                    job.chest = this.catalog.nearest(job.intent.village(), VillagerVillageFeatureKind.STORAGE,
                        view.position()).orElse(null);
                    if (job.chest == null) { job.finished = true; return false; }
                }
                var item = job.deposits.removeFirst();
                int amount = surplus.getOrDefault(item, 0);
                if (amount <= 0) { continue; }
                var at = VillagerWorldPositions.blockCenter(view.world(), job.chest.x(), job.chest.y(), job.chest.z());
                var request = new ContainerTransferRequest(VillagerOwnership.PLUGIN_KEY, job.intent.actor(), at,
                    ContainerTransferDirection.DEPOSIT, item, Math.min(1_024, amount),
                    Optional.empty(), Optional.empty(), Optional.empty());
                var admitted = this.inventory.submitContainerTransfer(request);
                if (admitted.value().isPresent()) {
                    job.transfer = admitted.value().orElseThrow();
                    job.transferRequest = request;
                    job.deadline = tick + 3_600L;
                    return true;
                }
                this.catalog.unreachable(job.chest);
                job.chest = null;
                job.deposits.addFirst(item);
            }
            job.finished = true;
            return false;
        } catch (RuntimeException unavailable) {
            return unknown(job);
        }
    }

    private static String pickupEvidence(Job job) {
        return "Forester pickup task=" + job.intent.task() + " request=" + job.pickup.value()
            + " drop=" + job.pickupRequest.exactItemEntity().orElseThrow();
    }

    private boolean unknown(Job job) {
        job.finished = true;
        this.logger.warning("Forester collection evidence unavailable for " + job.intent.task()
            + (job.pickup == null ? "" : " pickup=" + job.pickup.value())
            + "; no output credit, refund or automatic reissue.");
        return false;
    }

    /** Existing reserve policy, calculated only from the current usable inventory. */
    static Map<ItemKey, Integer> surplus(Map<ItemKey, Integer> counts) {
        final Map<ItemKey, Integer> surplus = new LinkedHashMap<>();
        var most = Arrays.stream(VillagerTreeKind.values())
            .max(Comparator.comparingInt(kind -> counts.getOrDefault(kind.log(), 0)));
        for (var kind : VillagerTreeKind.values()) {
            int logs = counts.getOrDefault(kind.log(), 0) - (most.filter(kind::equals).isPresent() ? LOG_RESERVE : 0);
            if (logs > 0) { surplus.put(kind.log(), logs); }
            int seeds = counts.getOrDefault(kind.sapling(), 0) - SEED_RESERVE;
            if (seeds > 0) { surplus.put(kind.sapling(), seeds); }
        }
        return Map.copyOf(surplus);
    }
}
