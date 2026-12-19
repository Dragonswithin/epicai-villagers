package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.BlockCoordinate;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Keeps the server thread's view of durable cooking reservations. Smelters, including ordinary ore
 * and repair-material jobs, share these exact station exclusions. A new resident at the same bed
 * cannot inherit an old batch. Journal failures never release a reservation in memory. A reservation held by an order
 * in review is released only by {@link #retireOldReviews}, once the review has stood {@link #REVIEW_RETIRE_MS}. An
 * order that cannot go on though Core knows what moved (a step refused several times in a row, or one that cannot be
 * built) is retired at once with the same record ({@link #retireNow}). A
 * retired order's furnace is remembered ({@link #leftBy}) until it is seen empty: what it still holds is that order's,
 * so the next smelter may take it out, where a furnace holding anything else is left as it is.
 */
final class VillagerCookingStations {
    /** How long an order stays in review before it is retired with a record: a game day of server time, twenty minutes. */
    static final long REVIEW_RETIRE_MS = 20L * 60L * 1000L;
    private record Station(UUID world, BlockCoordinate at) { }
    private final Map<UUID,Long> reviewSince = new HashMap<>();
    private final Map<Station,VillagerCookingBatch> leftovers = new HashMap<>();
    private final VillagerCookingJournal journal;
    private final Map<Station,VillagerCookingJournal.Order> stations = new HashMap<>();
    private final Map<ActorId,VillagerCookingJournal.Order> actors = new HashMap<>();

    private final java.util.logging.Logger log;
    private boolean available;
    private long retryAt = Long.MIN_VALUE;

    VillagerCookingStations(VillagerCookingJournal journal, java.util.logging.Logger log) {
        this.journal = journal;
        this.log = log;
        ready(0);
    }

    boolean ready(long tick) {
        if (!available && tick >= retryAt) {
            try {
                var retained = journal.active();
                stations.clear();
                actors.clear();
                retained.forEach(this::keep);
                leftovers.clear();
                journal.retiredUncleared().forEach(batch -> leftovers.put(new Station(batch.world(), batch.furnace()), batch));
                available = true;
            } catch (IOException failure) {
                retryAt = tick + 1200;
                log.warning("Cannot recover furnace reservations: " + failure.getMessage());
            }
        }
        return available;
    }

    private void keep(VillagerCookingJournal.Order order) {
        var batch = order.plan();
        stations.put(new Station(batch.world(), batch.furnace()), order);
        actors.put(batch.actor(),order);
    }

    boolean reserved(UUID world, VillagerWorkstationBlocks.Cell cell) {
        return stations.containsKey(new Station(world,new BlockCoordinate(cell.x(),cell.y(),cell.z())));
    }

    Optional<VillagerCookingJournal.Order> forActor(ActorId actor) { return Optional.ofNullable(actors.get(actor)); }

    void reserve(VillagerCookingBatch batch) throws IOException {
        journal.reserve(batch);
        keep(new VillagerCookingJournal.Order(batch,VillagerCookingJournal.Phase.ACTIVE));
    }

    List<VillagerCookingJournal.Order> unsettled() { return List.copyOf(actors.values()); }

    void cancelAbsentInput(VillagerCookingBatch batch) throws IOException {
        journal.cancelAbsentInput(batch);
        remove(batch);
    }

    private void remove(VillagerCookingBatch batch) {
        var original = new Station(batch.world(),batch.furnace());
        stations.computeIfPresent(original,(station,owner) -> owner.plan().equals(batch) ? null : owner);
        actors.computeIfPresent(batch.actor(),(actor,owner) -> owner.plan().equals(batch) ? null : owner);
    }

    /**
     * Retires with a record every order that has been in review for {@link #REVIEW_RETIRE_MS} (in the
     * question dialog: "Retire with a record"; live on the test server, a review in each of Firholt and Stonefield had kept the
     * village's only furnace for two days, so neither made charcoal, stone or ingots). A review seen for the first
     * time is dated now. A journal failure leaves the reservation as it is.
     *
     * @param nowMs the wall clock now
     * @return the orders retired this call, whose stations and actors are free again
     */
    List<VillagerCookingBatch> retireOldReviews(long nowMs) {
        final List<VillagerCookingBatch> retired = new java.util.ArrayList<>();
        for (var order : List.copyOf(actors.values())) {
            if (order.phase() != VillagerCookingJournal.Phase.REVIEW) { continue; }
            final var batch = order.plan();
            try {
                Long since = reviewSince.get(batch.id());
                if (since == null) {
                    since = journal.reviewSince(batch, nowMs);
                    reviewSince.put(batch.id(), since);
                }
                if (nowMs - since < REVIEW_RETIRE_MS) { continue; }
                journal.retire(batch, nowMs, "in review since " + java.time.Instant.ofEpochMilli(since) + "; retired with a record");
                remove(batch);
                reviewSince.remove(batch.id());
                leftovers.put(new Station(batch.world(), batch.furnace()), batch);
                retired.add(batch);
            } catch (IOException failure) {
                log.warning("Cannot retire the review of cooking order " + batch.id() + ": " + failure.getMessage());
            }
        }
        return retired;
    }

    /**
     * Retires an active order at once with the record a retired review gets, without the game day in review: its
     * phase passes through review to {@code CANCELLED}, its station and actor are free again, and its furnace is
     * remembered for the next smelter to clear. For an order that cannot go on while Core has said what moved, so
     * there is nothing a review would wait for (live 2026-11-29 on the test server: a refused step put a copper order in
     * review at 21:38:56 and its village's furnace was free again only at 22:00:46). Should the second write fail,
     * the order stands in review and {@link #retireOldReviews} retires it in its time.
     *
     * @param batch an active order
     * @param nowMs the wall clock now
     * @param detail why, for the record
     */
    void retireNow(VillagerCookingBatch batch, long nowMs, String detail) throws IOException {
        finish(batch, VillagerCookingJournal.Phase.REVIEW);
        journal.retire(batch, nowMs, detail);
        remove(batch);
        reviewSince.remove(batch.id());
        leftovers.put(new Station(batch.world(), batch.furnace()), batch);
    }

    /** @return the retired order whose leftovers a furnace may still hold, if any */
    Optional<VillagerCookingBatch> leftBy(UUID world, VillagerWorkstationBlocks.Cell cell) {
        return Optional.ofNullable(leftovers.get(new Station(world,new BlockCoordinate(cell.x(),cell.y(),cell.z()))));
    }

    /** Notes that a retired order's furnace was seen empty; a journal failure keeps it remembered for the next look. */
    void leftoversGone(UUID world, VillagerWorkstationBlocks.Cell cell, long nowMs) {
        final var station = new Station(world,new BlockCoordinate(cell.x(),cell.y(),cell.z()));
        final var batch = leftovers.get(station);
        if (batch == null) { return; }
        try {
            journal.cleared(batch, nowMs);
            leftovers.remove(station);
        } catch (IOException failure) {
            log.warning("Cannot record the emptied furnace of retired cooking order " + batch.id() + ": " + failure.getMessage());
        }
    }

    void finish(VillagerCookingBatch batch, VillagerCookingJournal.Phase phase) throws IOException {
        journal.finish(batch,phase);
        if (phase == VillagerCookingJournal.Phase.REVIEW) {
            keep(new VillagerCookingJournal.Order(batch,phase));
        } else {
            remove(batch);
        }
    }
}
