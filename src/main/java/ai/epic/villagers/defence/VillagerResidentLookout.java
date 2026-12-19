package ai.epic.villagers.defence;

import ai.epic.core.api.actor.ActorId;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;

/**
 * What {@link VillagerVillageDefence} asks about residents: which resident an entity is, whose
 * home a block lies in, which resident sees a player, and a line for a resident to say; and
 * where it reports a player the village has just turned against, so its guards come. The
 * runtime answers it from its latest capture and Core ({@code VillagerCaptureLookout} in
 * {@code ai.epic.villagers.runtime}); before the runtime binds one, {@link #NONE} knows no
 * resident, so nothing counts as an offence. Server-thread only.
 */
public interface VillagerResidentLookout {
    /** The lookout before the runtime binds one: it knows no resident and says nothing. */
    VillagerResidentLookout NONE = new VillagerResidentLookout() {
        @Override
        public Optional<Resident> byEntity(final UUID entityId) {
            return Optional.empty();
        }

        @Override
        public Optional<Resident> homeOwner(final Location block) {
            return Optional.empty();
        }

        @Override
        public Optional<Resident> witness(final UUID player, final Location at) {
            return Optional.empty();
        }

        @Override
        public void say(final ActorId speaker, final String line, final UUID listener) {
        }

        @Override
        public void report(final UUID player, final String villageKey, final Location at) {
        }
    };

    /**
     * Names the resident whose body an entity is.
     *
     * @param entityId the entity
     * @return the resident, or empty for any other entity
     */
    Optional<Resident> byEntity(UUID entityId);

    /**
     * Names the resident whose home holds a block: the resident whose bed is nearest, within a
     * home's reach of it.
     *
     * @param block the block's location
     * @return the owner, or empty when the block is in nobody's home
     */
    Optional<Resident> homeOwner(Location block);

    /**
     * Names an awake resident near a place who can see a player there.
     *
     * @param player the player's entity id
     * @param at where the player acts
     * @return the nearest resident that sees the player, or empty when none does
     */
    Optional<Resident> witness(UUID player, Location at);

    /**
     * Has a resident say a line above its head, turned toward the player it says it to, and sends
     * the line to that player's chat.
     *
     * @param speaker the speaking resident
     * @param line what it says, plain text of at most 128 characters
     * @param listener the player spoken to
     */
    void say(ActorId speaker, String line, UUID listener);

    /**
     * Reports a player a village holds hostile, seen offending it, as a threat its guards answer.
     *
     * @param player the player's entity id
     * @param villageKey the village
     * @param at where the player was seen
     */
    void report(UUID player, String villageKey, Location at);

    /**
     * A resident as village defence sees it.
     *
     * @param actorId the resident's Core actor
     * @param villageKey its village cluster key
     */
    record Resident(ActorId actorId, String villageKey) {
        /** Validates both parts. */
        public Resident {
            java.util.Objects.requireNonNull(actorId, "actorId");
            java.util.Objects.requireNonNull(villageKey, "villageKey");
        }
    }
}
