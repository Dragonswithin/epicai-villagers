package ai.epic.villagers.runtime;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.storage.VillagerDatabase;
import java.util.logging.Logger;

/** Explicit producer-journal setup for domain fixtures; durable-failure tests use the real supplied database. */
final class VillagerCraftFixture {
    private VillagerCraftFixture() { }
    static VillagerCraftDispatch dispatch(final VillagerCoreApiFixture core) { return dispatch(core,null); }
    static VillagerCraftDispatch dispatch(final VillagerCoreApiFixture core,final VillagerDatabase database) {
        return new VillagerCraftDispatch(new VillagerCraftTasks(database,Logger.getLogger("test")),core.inventory,Logger.getLogger("test"));
    }
}
