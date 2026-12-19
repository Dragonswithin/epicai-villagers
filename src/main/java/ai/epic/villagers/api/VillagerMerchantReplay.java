package ai.epic.villagers.api;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A page for the authorized private memory consumer. Advance its durable cursor after recording
 * every receipt by its original operation ID. Each page belongs to one Villagers database.
 *
 * @param receipts settled result-takes with the original paid bills and outputs
 * @param nextCursor source identity and sequence reached, including explicit gaps
 * @param highWater largest confirmed journal sequence when the page was read
 * @param gaps known interruptions or changes to this private source
 */
public record VillagerMerchantReplay(List<VillagerMerchantReceipt> receipts, VillagerEventCursor nextCursor,
                                long highWater, Set<Gap> gaps) {
    /** Gaps are reported without inventing the contents of an unobserved transfer. */
    public enum Gap { SOURCE_REPLACED, RETAINED_HISTORY_GAP, PRIOR_HISTORY_UNKNOWN, WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED }

    /** Copies receipt and gap collections so replay is independent of the active owner. */
    public VillagerMerchantReplay {
        receipts = List.copyOf(receipts);
        Objects.requireNonNull(nextCursor);
        gaps = Set.copyOf(gaps);
        if (highWater < nextCursor.sequence()) {
            throw new IllegalArgumentException("A merchant replay cursor cannot exceed the confirmed history.");
        }
    }
}
