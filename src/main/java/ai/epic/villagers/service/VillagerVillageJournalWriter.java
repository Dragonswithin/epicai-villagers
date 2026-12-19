package ai.epic.villagers.service;

import ai.epic.villagers.api.VillagerVillageEvent;
import ai.epic.villagers.storage.VillageJournalStorage;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongFunction;

/**
 * Owns the village stream's serial disk lane and its dedicated SQLite connection. Enable opens
 * the retained journal and checks its replay window before the first submission. Each worker job
 * takes immutable captures in gameplay order, gives each its durable sequence, and returns the
 * confirmed entries to {@link VillagerVillagePublication} for adoption on the server thread.
 * The writer reads no world or roster state. Disable drains submissions before merging storage.
 */
final class VillagerVillageJournalWriter implements AutoCloseable {
    record Result(VillagerPublicationJournal.Page history, List<VillagerVillageEvent> deliveries, IOException failure) {}

    private final VillageJournalStorage storage;
    private final VillagerPublicationJournal journal;
    private final ExecutorService lane;
    private VillagerPublicationJournal.Page current;

    VillagerVillageJournalWriter(VillagerDatabase gameplay) throws IOException {
        this.storage = VillageJournalStorage.open(gameplay);
        VillagerPublicationJournal opened = null;
        try {
            opened = new VillagerPublicationJournal(this.storage.writer(), VillagerPublicationJournal.Stream.VILLAGE);
            this.journal = opened;
            this.current = this.readWindow();
        } catch (IOException | RuntimeException failure) {
            if (opened != null) {
                try { opened.close(); } catch (IOException close) { failure.addSuppressed(close); }
            }
            try { this.storage.close(); } catch (IOException close) { failure.addSuppressed(close); }
            throw failure;
        }
        this.lane = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("villagers-village-journal").daemon(true).factory());
    }

    /** Called only during construction of the server-thread owner, before submitting work. */
    VillagerPublicationJournal.Page initial() { return this.current; }

    CompletableFuture<Result> submit(List<LongFunction<VillagerVillageEvent>> captures, boolean lost) {
        return CompletableFuture.supplyAsync(() -> this.write(captures, lost), this.lane);
    }

    private Result write(List<LongFunction<VillagerVillageEvent>> captures, boolean lost) {
        var deliveries = new ArrayList<VillagerVillageEvent>(captures.size());
        try {
            if (this.current == null) {
                this.journal.recoverGap();
                this.current = this.readWindow();
            }
            var rows = new ArrayList<>(this.current.entries());
            for (var capture : captures) {
                var event = capture.apply(this.journal.nextSequence());
                rows.add(this.journal.append(event.eventId(), event.worldId(), event.villageKey(),
                    VillagerVillageEventCodec.encode(event)));
                deliveries.add(event);
            }
            if (lost) {
                this.journal.unconfirmed();
                this.journal.recoverGap();
                this.current = this.readWindow();
            } else if (!captures.isEmpty()) {
                long head = this.journal.head();
                rows.removeIf(entry -> entry.sequence() <= head - VillagerPublicationJournal.CAPACITY);
                this.current = new VillagerPublicationJournal.Page(this.journal.source(), rows.getFirst().sequence(),
                    head, head, rows, false, false);
            }
            return new Result(this.current, List.copyOf(deliveries), null);
        } catch (IOException | RuntimeException failure) {
            this.journal.unconfirmed();
            this.current = null;
            return new Result(null, List.copyOf(deliveries), new IOException("Village journal write or recovery failed", failure));
        }
    }

    private VillagerPublicationJournal.Page readWindow() throws IOException {
        return this.journal.replay(Optional.empty(), 0, VillagerPublicationJournal.CAPACITY);
    }

    @Override public void close() throws IOException {
        try {
            this.lane.submit(() -> { this.journal.close(); return null; }).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted closing the village publication writer", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new IOException("Village publication writer could not close cleanly", failed.getCause());
        } finally {
            try { this.lane.close(); } finally { this.storage.close(); }
        }
    }
}
