package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.role.VillagerRoleKey;
import java.util.Set;

/** Declares one village-character policy that drives EpicAI-Core through its public API. */
public interface VillagerBehavior {
    /** @return the role this behavior owns */
    VillagerRoleKey role();

    /** @return platform capabilities the behavior cannot run without */
    Set<ActorCapability> requiredCoreCapabilities();
}
