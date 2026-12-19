package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import java.util.Map;

/** Exact physical evidence for the explicitly supplied operator pen fixture; no policy decision. */
final class VillagerPenProofEvidence {
    private VillagerPenProofEvidence() { }

    static boolean terminal(final ai.epic.core.api.world.WorldActionState state) {
        return state==ai.epic.core.api.world.WorldActionState.COMPLETED || state==ai.epic.core.api.world.WorldActionState.FAILED;
    }

    static boolean placement(final VillagerAnimalPenStore.Plan plan, final ActorId actor,
        final VillagerAnimalPenStore.Work work, final WorldActionReceipt receipt) {
        if (!receipt.requestId().value().equals(work.request()) || !receipt.actorId().equals(actor)
            || !actor.value().equals(work.actor()) || receipt.kind()!=WorldActionKind.PLACE_BLOCK
            || !receipt.target().worldId().equals(plan.world()) || receipt.target().y()!=plan.site().feetY()
            || !receipt.beforeBlockKey().equals("minecraft:air")) { return false; }
        return plan.perimeter().stream().anyMatch(block->receipt.target().x()==block.x()+0.5
            && receipt.target().z()==block.z()+0.5
            && receipt.afterBlockKey().equals(block.part()==VillagerAnimalPenLayout.Part.GATE ? plan.gate() : plan.fence())
            && receipt.inventoryDelta().equals(Map.of(new ItemKey(receipt.afterBlockKey()),-1)));
    }
}
