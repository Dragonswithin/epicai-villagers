package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Puts what a working resident carries in its main hand, through Core's inventory service, for
 * the farm, forest and herd session runners.
 *
 * <p>{@link #holdTool} keeps a held tool or takes a carried one in hand
 * ({@code inventory().selectHeldItem}); a resident that carries none holds nothing, since
 * Villagers supplies no tool (residents start with nothing) and the resident
 * wishes for one instead ({@link VillagerWishlists}). {@link #holdCarried} takes a carried item,
 * such as a seed or a sapling, in hand; a world action that uses an item acts with the held stack
 * (Core API 2.26). Villagers never changes an inventory itself. Server-thread only.</p>
 */
final class VillagerWorkTools {
    private final InventoryService inventory;

    VillagerWorkTools(final InventoryService inventory) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
    }

    /**
     * Puts a carried tool in the resident's hand.
     *
     * @param actorId resident actor
     * @param tool which carried items count as the tool
     * @return the tool the resident now holds, or empty when it carries none
     */
    Optional<ItemKey> holdTool(final ActorId actorId, final Predicate<ItemKey> tool) {
        final InventorySnapshot carried = this.inventory.snapshot(actorId).value().orElse(null);
        if (carried == null) {
            return Optional.empty();
        }
        final Optional<ItemKey> held = held(carried).filter(tool);
        if (held.isPresent()) {
            return held;
        }
        final Optional<ItemKey> carriedTool = carried.aggregateCounts().keySet().stream().filter(tool).findFirst();
        if (carriedTool.isPresent()
            && this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, actorId, carriedTool).succeeded()) {
            return carriedTool;
        }
        return Optional.empty();
    }

    /**
     * Takes a carried item in hand.
     *
     * @param actorId resident actor
     * @param item carried item
     * @return whether the resident now holds it
     */
    boolean holdCarried(final ActorId actorId, final ItemKey item) {
        final boolean held = this.inventory.snapshot(actorId).value()
            .flatMap(VillagerWorkTools::held)
            .filter(item::equals)
            .isPresent();
        return held || this.inventory.selectHeldItem(
            VillagerOwnership.PLUGIN_KEY, actorId, Optional.of(item)
        ).succeeded();
    }

    /** @return the item in the main hand */
    static Optional<ItemKey> held(final InventorySnapshot carried) {
        return Optional.ofNullable(carried.equipment().get(EquipmentSlot.MAIN_HAND)).map(ItemStackSnapshot::key);
    }
}
