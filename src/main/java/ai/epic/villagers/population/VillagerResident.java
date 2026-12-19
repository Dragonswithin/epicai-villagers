package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Objects;
import java.util.UUID;

/**
 * One Villagers-owned character occupying one village bed slot.
 *
 * <p>Core persists the actor's body, presentation, and equipment but exposes no name or
 * schedule back, so the character identity lives here and in {@link VillagerResidentRoster}.
 * The bed slot is the durable population reservation; the identity changes when a resident dies
 * and is replaced.</p>
 *
 * @param owner stable bed-slot owner key
 * @param identityId Villagers character identity, distinct from the Core actor id
 * @param identityName primary display name shown over the actor
 * @param scheduleKind named rhythm the runtime drives for this character
 * @param createdAtMillis wall-clock creation time
 * @param body the Core actor that carries this character. It is the id derived from the owner key unless the
 *     character changed beds: Core's rekey keeps the actor and changes only its owner key
 */
public record VillagerResident(
    VillageBedOwnerKey owner,
    UUID identityId,
    String identityName,
    VillagerScheduleKind scheduleKind,
    long createdAtMillis,
    ActorId body
) {
    /** A resident in the bed its body was made for. */
    public VillagerResident(final VillageBedOwnerKey owner, final UUID identityId, final String identityName,
        final VillagerScheduleKind scheduleKind, final long createdAtMillis) {
        this(owner, identityId, identityName, scheduleKind, createdAtMillis, null);
    }

    /** Validates the identity, normalizes the name and derives a body that was not given. */
    public VillagerResident {
        Objects.requireNonNull(owner, "owner");
        body = body == null ? owner.actorId() : body;
        Objects.requireNonNull(identityId, "identityId");
        scheduleKind = scheduleKind == null ? VillagerScheduleKind.STANDARD : scheduleKind;
        identityName = identityName == null ? "" : identityName.trim();
        if (identityName.isBlank()) {
            throw new IllegalArgumentException("A resident identity name is required.");
        }
        if (createdAtMillis < 0L) {
            throw new IllegalArgumentException("Resident creation time must be non-negative.");
        }
    }

    /** @return the bed-slot reservation key shared with debts and pending provisions */
    public String bedSlotKey() {
        return this.owner.bedSlotKey();
    }

    /** @return the Core actor that carries this character */
    public ActorId actorId() {
        return this.body;
    }

    /** @return whether this character lives in another bed than the one its body was made for */
    public boolean moved() {
        return !this.body.equals(this.owner.actorId());
    }

    /**
     * @param bed the bed the same character and body now own
     * @return this resident in that bed
     */
    public VillagerResident inBed(final VillageBedOwnerKey bed) {
        return new VillagerResident(bed, this.identityId, this.identityName, this.scheduleKind, this.createdAtMillis, this.body);
    }
}
