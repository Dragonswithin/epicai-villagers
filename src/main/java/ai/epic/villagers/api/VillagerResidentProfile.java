package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable identity of one Villagers-owned character as recorded in the resident roster.
 *
 * <p>The bed slot ({@link #bedSlotKey()}) is the durable population reservation: its Core owner
 * key and derived actor id name the same actor for as long as the bed exists. The character
 * occupying it ({@link #identityId()}, {@link #identityName()}) changes when the resident dies
 * and is replaced, so a memory consumer keys a person by identity id and a body by actor id.
 * The village key is the roster-level cluster of beds within 80 blocks of each other and is
 * shared by every resident of that village. Villagers derives every component from its own
 * bed-slot identity; a consumer reads them and never constructs a profile.</p>
 *
 * @param identityId Villagers character identity, distinct from the Core actor id
 * @param identityName display name shown over the body
 * @param actorId Core actor identity derived from the bed-slot owner key
 * @param ownerKey Core owner key reserving the bed slot, in the {@code epicai-villagers} namespace
 * @param bedSlotKey physical bed reservation key {@code world:x:y:z}
 * @param professionId canonical lowercase profession identifier such as {@code stone_mason}
 * @param professionDisplayName title-cased profession label such as {@code Stone Mason}
 * @param genderId canonical lowercase gender identifier, {@code male} or {@code female}
 * @param scheduleKind named rhythm the runtime drives for this character
 * @param villageKey stable key of the village the bed belongs to
 * @param createdAtMillis wall-clock time this character identity was recorded
 */
public record VillagerResidentProfile(
    UUID identityId,
    String identityName,
    ActorId actorId,
    OwnerKey ownerKey,
    String bedSlotKey,
    String professionId,
    String professionDisplayName,
    String genderId,
    VillagerScheduleKind scheduleKind,
    String villageKey,
    long createdAtMillis
) {
    /** Validates every component. */
    public VillagerResidentProfile {
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(ownerKey, "ownerKey");
        Objects.requireNonNull(scheduleKind, "scheduleKind");
        identityName = required(identityName, "identity name");
        bedSlotKey = required(bedSlotKey, "bed slot key");
        professionId = required(professionId, "profession id");
        professionDisplayName = required(professionDisplayName, "profession display name");
        genderId = required(genderId, "gender id");
        villageKey = required(villageKey, "village key");
        if (createdAtMillis < 0L) {
            throw new IllegalArgumentException("Resident creation time must be non-negative.");
        }
    }

    private static String required(final String value, final String label) {
        final String trimmed = value == null ? "" : value.trim();
        if (trimmed.isBlank()) {
            throw new IllegalArgumentException("A resident " + label + " is required.");
        }
        return trimmed;
    }
}
