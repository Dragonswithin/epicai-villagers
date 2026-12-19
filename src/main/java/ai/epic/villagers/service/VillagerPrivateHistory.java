package ai.epic.villagers.service;

import ai.epic.villagers.api.VillagerEventCursor;
import java.io.IOException;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/** Classifies confirmed private gift and sale journal gaps while keeping their sources and payloads independent. */
final class VillagerPrivateHistory {
    private VillagerPrivateHistory() {}

    static <E extends Enum<E>> Set<E> gaps(VillagerPublicationJournal.Page page, Optional<VillagerEventCursor> after,
                                           Class<E> codes) throws IOException {
        var result = EnumSet.noneOf(codes);
        if (page.sourceChanged()) { result.add(Enum.valueOf(codes, "SOURCE_REPLACED")); }
        long previous = page.sourceChanged() ? 0 : after.map(VillagerEventCursor::sequence).orElse(0L);
        for (var entry : page.entries()) {
            if (previous + 1 != entry.sequence()) { result.add(Enum.valueOf(codes, "RETAINED_HISTORY_GAP")); }
            if (entry.isGap()) {
                String reason = switch (entry.gap()) {
                    case "journal_started_prior_history_unknown" -> "PRIOR_HISTORY_UNKNOWN";
                    case "previous_writer_session_unconfirmed" -> "WRITER_SESSION_UNCONFIRMED";
                    case "append_or_commit_outcome_unconfirmed" -> "APPEND_UNCONFIRMED";
                    default -> throw new IOException("Unknown private history gap.");
                };
                result.add(Enum.valueOf(codes, reason));
            }
            previous = entry.sequence();
        }
        if (previous < page.next()) { result.add(Enum.valueOf(codes, "RETAINED_HISTORY_GAP")); }
        return result;
    }
}
