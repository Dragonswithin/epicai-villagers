package ai.epic.villagers.core;

import ai.epic.core.api.EpicAiCoreApi;
import java.util.Optional;
import org.bukkit.Server;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * Owns the Paper ServicesManager lookup for the installed EpicAI-Core API provider.
 *
 * <p>This is the only place Villagers touches Bukkit service registration for Core; every other
 * class receives the resolved {@link EpicAiCoreApi} or one of its services.</p>
 */
public final class EpicAiCoreAccess {
    private EpicAiCoreAccess() {
    }

    /**
     * Resolves the registered Core API, if EpicAI-Core has published one.
     *
     * @param server Paper server, possibly null during tests
     * @return the provider or empty when Core is absent or not yet enabled
     */
    public static Optional<EpicAiCoreApi> resolve(final Server server) {
        if (server == null) {
            return Optional.empty();
        }
        final RegisteredServiceProvider<EpicAiCoreApi> registration =
            server.getServicesManager().getRegistration(EpicAiCoreApi.class);
        return registration == null
            ? Optional.empty()
            : Optional.ofNullable(registration.getProvider());
    }
}
