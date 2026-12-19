package ai.epic.villagers.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.UUID;

/**
 * One resident lifecycle event.
 *
 * <p>For {@link VillagerResidentEventKind#REPLACED} the {@link #resident()} is the new
 * character and {@link #predecessor()} the retired one; for every other kind the predecessor
 * is empty and {@link #resident()} is the character the event concerns. Only a
 * {@link VillagerResidentEventKind#DIED} event carries a {@link #deathCause()} (since Villagers
 * API 1.1). A hunger event ({@link VillagerResidentEventKind#STARVING}, {@link VillagerResidentEventKind#AT_THE_EDGE},
 * {@link VillagerResidentEventKind#FED}, since 3.1) carries neither: it is told once when the resident's hunger
 * changes, and not again on a restart while it stays the same. Sequences and source/event IDs are
 * retained durably across restart; read confirmed history through {@link VillagerEventService#replay}.</p>
 *
 * @param sequence durable increasing sequence number within the journal source
 * @param sourceId persistent journal source identity
 * @param eventId persistent unique evidence identity, reused by replay
 * @param worldId actual world identity captured with the subject, not a current-world lookup on replay
 * @param kind what happened
 * @param resident the character the event concerns, or the successor for a replacement
 * @param predecessor the retired character for a replacement
 * @param deathCause for a death, Core's damage type path such as {@code mob_attack},
 *     {@code lava}, or {@code generic_kill}
 * @param serverTick server tick at publication
 * @param occurredAt wall-clock time at publication
 * @param villageMembers immutable recorded at-event actor/character pairs, or UNKNOWN; not physical witnesses
 */
public record VillagerResidentEvent(
    long sequence,
    UUID sourceId,
    UUID eventId,
    UUID worldId,
    VillagerResidentEventKind kind,
    VillagerResidentProfile resident,
    Optional<VillagerResidentProfile> predecessor,
    Optional<String> deathCause,
    long serverTick,
    Instant occurredAt,
    Optional<List<VillagerEventWitness>> villageMembers
) {
    /** Validates the components and the predecessor rule. */
    public VillagerResidentEvent {
        if (sequence < 1L) {
            throw new IllegalArgumentException("Event sequence must be positive.");
        }
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(sourceId,"sourceId");Objects.requireNonNull(eventId,"eventId");Objects.requireNonNull(worldId,"worldId");
        villageMembers=Objects.requireNonNull(villageMembers,"villageMembers").map(List::copyOf);
        if(villageMembers.filter(members->members.size()>VillagerEventService.MAX_EVENT_MEMBERS
            || members.stream().map(VillagerEventWitness::characterId).distinct().count()!=members.size()).isPresent()) {
            throw new IllegalArgumentException("Historical membership must be complete/bounded or UNKNOWN, never truncated.");
        }
        Objects.requireNonNull(resident, "resident");
        predecessor = predecessor == null ? Optional.empty() : predecessor;
        deathCause = deathCause == null ? Optional.empty() : deathCause;
        Objects.requireNonNull(occurredAt, "occurredAt");
        if ((kind == VillagerResidentEventKind.REPLACED) != predecessor.isPresent()) {
            throw new IllegalArgumentException(
                "Exactly the replacement event carries a predecessor."
            );
        }
        if (deathCause.isPresent() && kind != VillagerResidentEventKind.DIED) {
            throw new IllegalArgumentException("Only a death event carries a death cause.");
        }
    }
    /** @return this exact confirmed evidence's persistent cursor */
    public VillagerEventCursor cursor() { return new VillagerEventCursor(this.sourceId,this.sequence); }
}
