package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;

import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;

/**
 * Builds the Core requests a farm work session submits.
 *
 * <p>World actions name the exact block and its expected key, carry an authorization for the
 * resident's own owner key limited to breaking and item-on-block use for
 * {@link #AUTHORIZATION_LIFETIME}, use Core's strict single-block constraints (protection
 * approval, consumption from the actor's own items, attribution to the actor), and ask for
 * Core's approach (API 2.32): Core walks the farmer to a stand point beside the block, never on
 * the field cell itself, whose eyes reach and see it, which suits blocks at the farmer's own
 * height. Harvests break the crop above a cell, tills use the hoe on trampled soil, plantings
 * use the seed on farmland. Each crop pickup names a ground item from the original break,
 * capped by the actual quantity it emitted and within {@link #PICKUP_RADIUS_BLOCKS} of the farmer; deposits name the storage block. Pure builders; nothing is submitted here.</p>
 */
final class VillagerFarmRequests {
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_farm_work";
    static final double PICKUP_RADIUS_BLOCKS = 6.0D;
    static final int PICKUP_MAXIMUM = 64;

    private VillagerFarmRequests() {
    }

    static WorldActionRequest harvest(
        final VillagerFarmSession session,
        final VillagerFarmCell cell,
        final VillagerCropKind crop,
        final Instant now
    ) {
        return action(session, WorldActionKind.BREAK_BLOCK, cell, 1, crop.blockKey(), Optional.empty(), now).withTrackedBreakDrops();
    }

    static WorldActionRequest till(
        final VillagerFarmSession session,
        final VillagerFarmCell cell,
        final ItemKey hoe,
        final Instant now
    ) {
        return action(
            session, WorldActionKind.USE_ITEM_ON_BLOCK, cell, 0, VillagerCropKind.TRAMPLED_SOIL, Optional.of(hoe), now
        );
    }

    static WorldActionRequest plant(
        final VillagerFarmSession session,
        final VillagerFarmCell cell,
        final ItemKey seed,
        final Instant now
    ) {
        return action(
            session, WorldActionKind.USE_ITEM_ON_BLOCK, cell, 0, VillagerCropKind.FARMLAND, Optional.of(seed), now
        );
    }

    static PickupRequest pickup(final VillagerFarmSession session, final VillagerFarmSession.Drop drop) {
        return new PickupRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, Optional.of(drop.stack().entityId()), Optional.of(drop.stack().item()),
            PICKUP_RADIUS_BLOCKS, Math.min(PICKUP_MAXIMUM, drop.stack().amount()), Optional.empty(), Optional.empty()
        ).withBreakOrigin(drop.harvest());
    }

    static ContainerTransferRequest deposit(
        final VillagerFarmSession session,
        final WorldPosition container,
        final ItemKey item,
        final int amount
    ) {
        return new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, session.actorId, container,
            ContainerTransferDirection.DEPOSIT, item, Math.min(1_024, amount),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        );
    }

    /** @return the block above the patch's spot, from which the nearest storage is chosen */
    static Location spot(final VillagerFarmSession session) {
        return new Location(
            session.world, session.spot.x() + 0.5D, session.spot.y() + 1.0D, session.spot.z() + 0.5D
        );
    }

    private static WorldActionRequest action(
        final VillagerFarmSession session,
        final WorldActionKind kind,
        final VillagerFarmCell cell,
        final int dy,
        final String expectedBlockKey,
        final Optional<ItemKey> carried,
        final Instant now
    ) {
        return new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()),
            session.actorId,
            kind,
            VillagerWorldPositions.blockCenter(session.world, cell.x(), cell.y() + dy, cell.z()),
            carried,
            expectedBlockKey,
            new WorldActionAuthorization(
                VillagerOwnership.PLUGIN_KEY,
                session.ownerKey,
                Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.USE_ITEM_ON_BLOCK),
                PURPOSE,
                now.plus(AUTHORIZATION_LIFETIME)
            ),
            VillagerMutations.forAction(kind, expectedBlockKey),
            true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        );
    }
}
