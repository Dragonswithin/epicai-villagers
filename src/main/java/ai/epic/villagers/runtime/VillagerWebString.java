package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Optional;

/**
 * Requests the string from the original native cobweb cut for a cave gatherer or a quarry miner.
 * The server-thread caller supplies its completed break and target cell. Core checks the original
 * body and unmerged item through physical pickup. A tool that produced a web or nothing provides
 * no string, even when ordinary loose string is lying within reach of the worker.
 */
final class VillagerWebString {
    static final ItemKey STRING = new ItemKey(VillagerMineBlocks.STRING);

    private VillagerWebString() { }

    static ApiResult<PickupRequestId> pickup(final WorldActionService actions, final InventoryService inventory,
        final ActorId worker, final WorldActionRequestId original, final WorldPosition cell, final double radius) {
        final var output = actions.receipt(original).value()
            .filter(receipt -> receipt.requestId().equals(original) && receipt.actorId().equals(worker)
                && receipt.target().equals(cell) && receipt.kind() == WorldActionKind.BREAK_BLOCK
                && receipt.beforeBlockKey().equals(VillagerMineBlocks.COBWEB))
            .stream().flatMap(receipt -> receipt.breakDrops().stream())
            .filter(drop -> drop.worldId().equals(cell.worldId()) && drop.item().equals(STRING)).findFirst();
        if (output.isEmpty()) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "original_web_string_absent", "The original web cut has no recorded string.");
        }
        final var drop = output.orElseThrow();
        return inventory.submitPickup(new PickupRequest(VillagerOwnership.PLUGIN_KEY, worker,
            Optional.of(drop.entityId()), Optional.of(drop.item()), radius, Math.min(64, drop.amount()),
            Optional.empty(), Optional.empty()).withBreakOrigin(original));
    }
}
