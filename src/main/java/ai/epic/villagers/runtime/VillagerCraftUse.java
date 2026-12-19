package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerRequestId;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/** One production boundary from observed craft truth to atomic material/output accounting. */
final class VillagerCraftUse {
    private VillagerCraftUse() { }
    static boolean write(final Optional<VillagerCraftEvidence> receipt,final VillagerObligations obligations,final Logger logger,
        final VillagerRequestId request,final UUID identity,final UUID world,final ActorId crafter,final UUID lastCraft,final ItemKey ordered) {
        if(receipt.isEmpty() || !receipt.orElseThrow().craft().equals(lastCraft) || !receipt.orElseThrow().actor().equals(crafter)) { return false; }
        final var consumed=receipt.orElseThrow().consumed();final var made=receipt.orElseThrow().made();
        if (obligations!=null) {
            try { obligations.crafted(request,identity,lastCraft,world,consumed,made,ordered,receipt.orElseThrow().raw()); }
            catch (java.io.IOException failure) {
                logger.warning("What craft order "+request+"'s craft used was not written ("+failure.getMessage()+").");
                return false;
            }
        }
        return true;
    }
}
