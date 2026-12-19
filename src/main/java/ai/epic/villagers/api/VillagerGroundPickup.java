package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import java.util.Objects;
import java.util.UUID;

/**
 * Original Core receipt for the agreed units of a one-way gift taken from a specific ground item.
 * The enclosing request identifies the original offer, donor and recipient.
 * @param requestId original native pickup request
 * @param receiptId original Core receipt
 * @param itemEntityId original player-thrown entity
 * @param item material physically taken
 * @param amount number of units actually received
 */
public record VillagerGroundPickup(PickupRequestId requestId, UUID receiptId, UUID itemEntityId, ItemKey item, int amount) {
    /** Validates the receipt references and actual count. */
    public VillagerGroundPickup {
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(receiptId);
        Objects.requireNonNull(itemEntityId);
        Objects.requireNonNull(item);
        if (amount <= 0) { throw new IllegalArgumentException("A pickup must have moved at least one item."); }
    }
}
