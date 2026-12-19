package ai.epic.villagers.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One encounter event (since Villagers API 2.9), delivered through
 * {@link VillagerEncounterService#subscribe} and replayed by {@link VillagerEncounterService#recent}.
 * Sequences are strictly increasing within one server process and independent of resident and
 * village event sequences.
 *
 * @param sequence process-local increasing sequence number
 * @param kind what happened
 * @param encounter the encounter as it stood then; after {@link VillagerEncounterEventKind#EXTENDED}
 *     its new end
 * @param endReason for {@link VillagerEncounterEventKind#ENDED} one of the
 *     {@code VillagerEncounterService.END_*} codes; empty for the other kinds
 * @param serverTick server tick at publication
 * @param occurredAt wall-clock time at publication
 */
public record VillagerEncounterEvent(
    long sequence,
    VillagerEncounterEventKind kind,
    VillagerEncounter encounter,
    Optional<String> endReason,
    long serverTick,
    Instant occurredAt
) {
    /** Validates the components. */
    public VillagerEncounterEvent {
        if (sequence < 1L) {
            throw new IllegalArgumentException("Event sequence must be positive.");
        }
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(encounter, "encounter");
        Objects.requireNonNull(occurredAt, "occurredAt");
        endReason = endReason == null ? Optional.empty() : endReason;
        if ((kind == VillagerEncounterEventKind.ENDED) != endReason.isPresent()) {
            throw new IllegalArgumentException("Exactly an ended encounter carries its reason.");
        }
    }
}
