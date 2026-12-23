package ai.epic.villagers.tools;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.plugin.Plugin;

/**
 * Opens the AI tools for the plugin's entry class: reads {@code ai-tools.access}, and unless it is {@link ToolAccess#OFF}
 * serves {@link VillageTools} with that access through {@link ToolSocket} in the plugin's data folder, with the live
 * operations and every change on the server thread.
 *
 * <p>The tools are an extra. A socket that cannot open is a warning and the villages run on without it. The setting counts
 * until the plugin stops; nothing reads it again. The returned step closes the tools; the plugin runs it first at disable,
 * before any owner they ask is stopped, and it removes the socket file. Called on the server thread.</p>
 */
public final class VillageToolStartup {
    private static final String ACCESS = "ai-tools.access";
    private static final Runnable NOTHING_OPEN = () -> { };

    private VillageToolStartup() {
    }

    /**
     * @param plugin the enabled plugin
     * @param owners the owners the operations ask
     * @return closes the tools; does nothing when they are off or did not open
     */
    public static Runnable open(final Plugin plugin, final VillageToolOwners owners) {
        final Logger logger = plugin.getLogger();
        final ToolAccess access = ToolAccess.of(plugin.getConfig().get(ACCESS), logger);
        if (access == ToolAccess.OFF) {
            return NOTHING_OPEN;
        }
        try {
            return ToolSocket.open(plugin.getDataFolder().toPath(), VillageTools.catalog(owners), access,
                task -> plugin.getServer().getScheduler().runTask(plugin, task), logger)::close;
        } catch (final IOException failure) {
            logger.log(Level.WARNING, "The AI tools could not open; the villages run on without them.", failure);
            return NOTHING_OPEN;
        }
    }
}
