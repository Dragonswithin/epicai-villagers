package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.actor.ActorId;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class VillagerPersonalStorageSchedulerTest {
    @Test void itsOwnSyntheticWorkClaimDoesNotCancelAnApproachingPrivateTransfer() {
        var owner = ActorId.random();
        var farmer = ActorId.random();
        assertEquals(Set.of(farmer), VillagerRuntimeHost.personalStorageBusy(
            Map.of("field work", Set.of(owner, farmer)), Set.of(owner), Set.of(farmer)));
    }

    @Test void anActualHoldOrOtherOwnerStillPreemptsThatSameResident() {
        var owner = ActorId.random();
        assertTrue(VillagerRuntimeHost.personalStorageBusy(
            Map.of("field work", Set.of(owner), "engaged", Set.of(owner)), Set.of(owner), Set.of()).contains(owner));
        assertTrue(VillagerRuntimeHost.personalStorageBusy(
            Map.of("field work", Set.of(owner)), Set.of(owner), Set.of(owner)).contains(owner), "current foreign work is never subtracted");
    }
}
