package ai.epic.villagers.service;

import ai.epic.villagers.api.VillagerWarningService;
import ai.epic.villagers.runtime.VillagerWarningPresentations;
import java.util.Objects;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;

/** Optional consumer teardown without a dependency on its implementation or service availability. */
public final class VillagerWarningPresenterLifecycle implements Listener {
    private final VillagerWarningPresentations presentations;

    /** @param presentations the single owner-scoped presenter registration */
    public VillagerWarningPresenterLifecycle(final VillagerWarningPresentations presentations) {
        this.presentations = Objects.requireNonNull(presentations, "presentations");
    }

    /** @param event actual Paper plugin teardown */
    @EventHandler
    public void disabled(final PluginDisableEvent event) {
        if (event.getPlugin().getName().equalsIgnoreCase(VillagerWarningService.HOLDER.value())) {
            this.presentations.consumerStopped();
        }
    }
}
