package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.Objects;
import java.util.UUID;

/**
 * A private offer to return the original ground entity to its recorded dropper. Core preserves
 * the entire native stack separately from the finder's inventory. Its material and amount here
 * describe the offer and grant no authority to create inventory items.
 *
 * @param claim original dropped item entity UUID, also the one-use return address
 * @param player original dropper
 * @param actor Core actor who found it
 * @param character Villagers character identity at the find
 * @param body native body at the find
 * @param world original world UUID
 * @param residentName recorded name of the finder
 * @param item native stack material
 * @param amount number held in the original entity
 * @param state observed custody or requested release
 */
public record VillagerFoundItem(UUID claim, UUID player, ActorId actor, UUID character, UUID body,
        UUID world, String residentName, ItemKey item, int amount, State state) {
    /** Validates immutable parties and native stack description. */
    public VillagerFoundItem {
        Objects.requireNonNull(claim);
        Objects.requireNonNull(player);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(character);
        Objects.requireNonNull(body);
        Objects.requireNonNull(world);
        Objects.requireNonNull(residentName);
        Objects.requireNonNull(item);
        Objects.requireNonNull(state);
        if (amount < 1 || residentName.isBlank()) throw new IllegalArgumentException("Invalid found stack.");
    }

    /** Physical disposition of the original. */
    public enum State {
        /** Finder holds the original for its dropper. */ HELD,
        /** The owner asked for it back and release has not been confirmed. */ PENDING_RETURN,
        /** Core released the original at its owner's feet for ordinary pickup. */ RETURNED
    }
}
