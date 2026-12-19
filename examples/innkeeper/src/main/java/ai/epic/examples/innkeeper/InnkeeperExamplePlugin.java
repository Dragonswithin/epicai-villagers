package ai.epic.examples.innkeeper;

import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.capability.ActorCapability;
import java.util.Set;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Minimal independent EpicAI-Core consumer used to prove EpicAI Villagers is optional.
 *
 * <p>The plugin resolves {@link EpicAiCoreApi} from Paper's ServicesManager, checks the API
 * generation it was compiled for and the platform capabilities an innkeeper would need, and
 * stops there. It owns no actors; its only state is the owner-key convention a real innkeeper
 * behavior would use for its lifecycle ownership.</p>
 */
public final class InnkeeperExamplePlugin extends JavaPlugin {
    /** Owner namespace; it must equal the submitting plugin key for Core to grant ownership. */
    private static final String OWNER_NAMESPACE = "innkeeper-example";
    private static final PluginKey PLUGIN_KEY = new PluginKey(OWNER_NAMESPACE);
    private static final ApiVersion REQUIRED_API = new ApiVersion(3, 0);
    private static final Set<ActorCapability> REQUIRED_CAPABILITIES = Set.of(
        ActorCapability.LOCAL_NAVIGATION,
        ActorCapability.PHYSICAL_STATE
    );

    @Override
    public void onEnable() {
        final RegisteredServiceProvider<EpicAiCoreApi> registration =
            this.getServer().getServicesManager().getRegistration(EpicAiCoreApi.class);
        final EpicAiCoreApi api = registration == null ? null : registration.getProvider();
        if (api == null
            || !api.apiVersion().supports(REQUIRED_API)
            || !api.capabilities().platformCapabilities().containsAll(REQUIRED_CAPABILITIES)) {
            this.getLogger().severe("Compatible EpicAI-Core API is unavailable; disabling example.");
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.getLogger().info(
            "Independent innkeeper example ready against EpicAI-Core API " + api.apiVersion()
        );
    }

    /**
     * Builds the stable owner key one innkeeper shop would use for its actor.
     *
     * @param shopId lowercase shop identifier
     * @return owner key in this plugin's namespace
     */
    static OwnerKey ownerKey(final String shopId) {
        return new OwnerKey(OWNER_NAMESPACE, shopId);
    }

    /** @return the plugin key every Core request from this example identifies itself with */
    static PluginKey pluginKey() {
        return PLUGIN_KEY;
    }
}
