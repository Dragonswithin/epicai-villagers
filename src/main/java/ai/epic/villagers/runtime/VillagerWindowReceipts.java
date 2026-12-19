package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Reads the originals still awaiting native gift or merchant receipts on the server thread.
 * Each menu owner verifies its own physical result. Four concurrent reads per owner bound
 * native journal work. Shutdown discards scheduled reads, and the next owner reconstructs them
 * from the persisted player-item authority without repeating a result take, close or return.
 */
final class VillagerWindowReceipts<R> {
    /** Returns true only after a terminal receipt has been reconciled for its original session. */
    interface Reconcile<R> { boolean accept(UUID session, R receipt) throws IOException; }

    private final VillagerPlayerItemAuthority authority;
    private final Supplier<Instant> clock;
    private final Function<UUID, CompletionStage<ApiResult<R>>> reader;
    private final Reconcile<R> reconcile;
    private final ArrayDeque<UUID> queue = new ArrayDeque<>();
    private final Set<UUID> pending = new HashSet<>();
    private int reading;
    private boolean active = true;

    VillagerWindowReceipts(VillagerPlayerItemAuthority authority, VillagerPlayerItemAuthority.Act act,
                           Supplier<Instant> clock, Function<UUID, CompletionStage<ApiResult<R>>> reader,
                           Reconcile<R> reconcile) {
        this.authority = authority;
        this.clock = clock;
        this.reader = reader;
        this.reconcile = reconcile;
        for (var entry : authority.pendingWindows(act)) { watch(entry.intent().offer()); }
    }

    boolean mayOpen(UUID character, UUID player) {
        return active && authority.mayOpenWindow(character, player);
    }

    void watch(UUID session) {
        if (pending.add(session)) { queue.addLast(session); }
    }

    void tick() {
        if (!active) { return; }
        int allowance = Math.min(4 - reading, queue.size());
        for (int i = 0; i < allowance; i++) {
            UUID session = queue.removeFirst();
            var entry = authority.get(session).orElse(null);
            if (entry == null || entry.state() == VillagerPlayerItemAuthority.State.EXPIRED ||
                (entry.state() == VillagerPlayerItemAuthority.State.OPEN && !clock.get().isBefore(entry.intent().expiresAt())
                    && authority.abandonUnconsumed(session))) {
                pending.remove(session);
                continue;
            }
            reading++;
            try {
                reader.apply(session).whenComplete((result, error) -> {
                    reading--;
                    if (!active) { return; }
                    boolean complete = false;
                    try {
                        complete = error == null && result != null && result.outcome() == ApiOutcome.SUCCESS
                            && result.value().isPresent() && reconcile.accept(session, result.value().get());
                    } catch (IOException | RuntimeException unavailable) {
                        // The owner retries observation of the same operation after uncertain publication.
                    }
                    if (complete) { pending.remove(session); } else { queue.addLast(session); }
                });
            } catch (RuntimeException unavailable) {
                reading--;
                queue.addLast(session);
            }
        }
    }

    void close() { active = false; queue.clear(); pending.clear(); }
}
