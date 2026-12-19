package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * A hostile mob a resident killed (since Villagers API 3.10), carried by a {@link VillagerVillageEventKind#HOSTILE_KILLED}
 * event: who killed it, what it was, and where it fell. From Core's {@code actor_killed} event, which names the actor
 * whose blow or arrow killed a creature; a death by fall, fire or lava after a knock names nobody and is not told.
 *
 * @param identityId the resident's character
 * @param entityTypeKey the mob's Minecraft type, such as {@code minecraft:zombie}
 * @param worldId the world it fell in
 * @param x where it fell
 * @param y where it fell
 * @param z where it fell
 */
public record VillagerKill(UUID identityId, String entityTypeKey, UUID worldId, double x, double y, double z) {
    /** Validates the components. */
    public VillagerKill {
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(entityTypeKey, "entityTypeKey");
        Objects.requireNonNull(worldId, "worldId");
    }
}
