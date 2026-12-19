package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupStance;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * One native stack emitted by a resident's original block break. Quarry and barricade workers read
 * these on the server thread from the original cell's receipt. Core validates the same body,
 * ground entity and complete stack at pickup. The work order owns any nearby stance choice, retry or cancellation.
 */
record VillagerBreakYield(WorldActionRequestId origin, WorldActionDrop stack) {
    /** Reads a completed break only when the receipt still names this actor, request and cell. */
    static Optional<WorldActionReceipt> receipt(final WorldActionService actions, final WorldActionRequestId origin,
        final ActorId worker, final UUID world, final int x, final int y, final int z) {
        return actions.receipt(origin).value()
            .filter(receipt -> receipt.requestId().equals(origin) && receipt.actorId().equals(worker)
                && receipt.kind() == WorldActionKind.BREAK_BLOCK && receipt.target().worldId().equals(world)
                && Math.floor(receipt.target().x()) == x && Math.floor(receipt.target().y()) == y
                && Math.floor(receipt.target().z()) == z);
    }

    static List<VillagerBreakYield> read(final WorldActionService actions, final WorldActionRequestId origin,
        final ActorId worker, final UUID world, final int x, final int y, final int z) {
        return receipt(actions, origin, worker, world, x, y, z)
            .stream().flatMap(receipt -> receipt.breakDrops().stream()).filter(drop -> drop.worldId().equals(world))
            .map(drop -> new VillagerBreakYield(origin, drop)).toList();
    }

    /**
     * Finds nearby footing for the same loaded body and exact original stack. The stance is {@link VillagerFieldPickup}'s
     * and carries its farmland-protected ground, under which Core walks on ground only, with no jump and no drop past
     * its step height: it serves a doorway's level floor, and a quarry, whose stair is all one-block rises and drops,
     * does not ask it (live 2026-11-29 on the test server: all six such quarry pickups ended {@code approach_failed_first=none}).
     */
    Optional<PickupStance> nearbyStance(final VillagerResidentView view) {
        final var source = this.stack;
        if (!view.world().getUID().equals(source.worldId())
            || !view.snapshot().providerKey().value().equals(source.bodyId().toString())
            || !(view.world().getEntity(source.entityId()) instanceof org.bukkit.entity.Item item) || !item.isValid()) {
            return Optional.empty();
        }
        final var stack = item.getItemStack();
        if (stack.getAmount() != source.amount() || !stack.getType().getKey().toString().equals(source.item().value())) {
            return Optional.empty();
        }
        return VillagerFieldPickup.choose(view, VillagerWorldPositions.of(item.getLocation()));
    }

    ApiResult<PickupRequestId> pickup(final InventoryService inventory, final ActorId worker, final double radius,
                                      final String job, final Logger logger) {
        return this.pickup(inventory, worker, radius, job, logger, Optional.empty());
    }

    ApiResult<PickupRequestId> pickup(final InventoryService inventory, final ActorId worker, final double radius,
                                      final String job, final Logger logger, final Optional<PickupStance> stance) {
        final var pickup = new PickupRequest(VillagerOwnership.PLUGIN_KEY, worker,
            Optional.of(this.stack.entityId()), Optional.of(this.stack.item()), radius, this.stack.amount(),
            Optional.empty(), Optional.empty()).withBreakOrigin(this.origin);
        final var result = stance.map(value -> inventory.submitPickup(pickup, value))
            .orElseGet(() -> inventory.submitPickup(pickup));
        result.value().ifPresent(request -> logger.info(job + " pickup requested: actor=" + worker + " break=" + this.origin.value()
            + " pickup=" + request.value() + " entity=" + this.stack.entityId() + " item=" + this.stack.item().value()
            + " spawned=" + this.stack.amount()));
        return result;
    }
}
