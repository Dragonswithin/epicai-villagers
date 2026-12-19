package ai.epic.villagers.api;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Confirmed immutable resident-history page, with missing/unconfirmed history stated explicitly. */
public record VillagerResidentReplay(UUID sourceId,List<VillagerResidentEvent> events,VillagerEventCursor nextCursor,
    long oldestSequence,long highWater,Set<Gap> gaps) {
    /** Reasons history cannot be interpreted as complete; none invents a resident transition. */
    public enum Gap { SOURCE_REPLACED, RETENTION_OR_WORLD_RESET, PRIOR_HISTORY_UNKNOWN, WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED }
    /** Copies the bounded evidence and validates the confirmed cursor's source. */
    public VillagerResidentReplay {
        Objects.requireNonNull(sourceId,"sourceId");events=List.copyOf(events);gaps=Set.copyOf(gaps);Objects.requireNonNull(nextCursor,"nextCursor");
        if(!sourceId.equals(nextCursor.sourceId()) || oldestSequence<1 || highWater<0 || nextCursor.sequence()>highWater) { throw new IllegalArgumentException("Invalid resident replay boundary."); }
    }
}
