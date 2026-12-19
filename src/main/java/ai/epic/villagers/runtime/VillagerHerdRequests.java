package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.control.EntityInteractionRequest;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds the Core requests a livestock work session submits.
 *
 * <p>Shearing and feeding are one {@code USE_HELD_ITEM} entity interaction each (Core API 2.45)
 * with the shears or the feed already in hand; Core walks the keeper within reach of the animal
 * and applies a player's result. Feed is withdrawn from, and wool deposited into, the storage
 * block the session chose; wool pickups look for one color within {@link #PICKUP_RADIUS_BLOCKS}
 * of the keeper. Pure builders; nothing is submitted here.</p>
 */
final class VillagerHerdRequests {
    static final double PICKUP_RADIUS_BLOCKS = 6.0D;
    static final int PICKUP_MAXIMUM = 64;
    /** Feed fetched from storage at once: enough for several breedings. */
    static final int FEED_WITHDRAWAL = 8;

    private VillagerHerdRequests() {
    }

    static EntityInteractionRequest use(final VillagerHerdSession session, final UUID animal) {
        return new EntityInteractionRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, EntityAction.USE_HELD_ITEM, Optional.of(animal)
        );
    }

    static PickupRequest pickup(final VillagerHerdSession session, final ItemKey item, final UUID entity) {
        return new PickupRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, Optional.of(entity), Optional.of(item),
            PICKUP_RADIUS_BLOCKS, PICKUP_MAXIMUM, Optional.empty(), Optional.empty()
        );
    }

    static ContainerTransferRequest withdrawFeed(final VillagerHerdSession session, final WorldPosition container) {
        return new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, container,
            ContainerTransferDirection.WITHDRAW, session.kind.feed().getFirst(), session.feedWithdrawal,
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        );
    }

    static ContainerTransferRequest deposit(final VillagerHerdSession session, final ItemKey item, final int amount) {
        return new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, session.container,
            ContainerTransferDirection.DEPOSIT, item, Math.min(1_024, amount),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        );
    }
}
