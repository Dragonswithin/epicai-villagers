package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class VillagerPenProofEvidenceTest {
    private final UUID world=UUID.randomUUID();
    private final ActorId actor=new ActorId(UUID.randomUUID());
    private final VillagerAnimalPenStore.Plan plan=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"operator-proof",this.world,
        "minecraft:sheep",new VillagerAnimalPenLayout.Site(2193,65,2145),"minecraft:oak_fence","minecraft:oak_fence_gate",false,Optional.empty());
    private final VillagerAnimalPenStore.Work work=new VillagerAnimalPenStore.Work(UUID.randomUUID(),this.actor.value(),UUID.randomUUID(),0);

    private WorldActionReceipt receipt(final ActorId actor, final UUID request, final WorldPosition cell,
        final String before, final String after, final int debit) {
        return new WorldActionReceipt(new WorldActionRequestId(request),actor,WorldActionKind.PLACE_BLOCK,cell,before,after,
            Map.of(new ItemKey(after),debit),"fixture",Instant.EPOCH);
    }
    private WorldPosition at(final int x,final int z) { return new WorldPosition(this.world,"example:flat",x+.5,65,z+.5,0,0); }

    @Test void cleanupWaitsForPhysicalTerminalTruthIncludingAfterRestart() {
        for (var state:ai.epic.core.api.world.WorldActionState.values()) {
            assertEquals(state==ai.epic.core.api.world.WorldActionState.COMPLETED || state==ai.epic.core.api.world.WorldActionState.FAILED,
                VillagerPenProofEvidence.terminal(state));
        }
    }

    @Test void actualFenceAndGateReceiptsRequireTheExactPhysicalCellAndDebit() {
        assertTrue(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2193,2145),"minecraft:air","minecraft:oak_fence",-1)));
        assertTrue(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2196,2145),"minecraft:air","minecraft:oak_fence_gate",-1)));
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2196,2145),"minecraft:air","minecraft:oak_fence",-1)));
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2193,2145),"minecraft:air","minecraft:oak_fence",0)));
    }

    @Test void unrelatedActorRequestOrExistingBlockCannotBecomeFixtureProof() {
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(new ActorId(UUID.randomUUID()),this.work.request(),this.at(2193,2145),"minecraft:air","minecraft:oak_fence",-1)));
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,UUID.randomUUID(),this.at(2193,2145),"minecraft:air","minecraft:oak_fence",-1)));
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2193,2145),"minecraft:oak_fence","minecraft:oak_fence",-1)));
        assertFalse(VillagerPenProofEvidence.placement(this.plan,this.actor,this.work,
            this.receipt(this.actor,this.work.request(),this.at(2194,2146),"minecraft:air","minecraft:oak_fence",-1)));
    }
}
