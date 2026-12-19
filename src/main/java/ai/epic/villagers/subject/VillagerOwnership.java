package ai.epic.villagers.subject;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.OwnerKey;

/**
 * Names the single EpicAI-Core identity EpicAI Villagers acts under.
 *
 * <p>Core grants lifecycle ownership only when the submitting {@link PluginKey} equals the
 * {@link OwnerKey} namespace, so both are the one constant {@link #OWNER_NAMESPACE}. Every
 * Villagers request to Core identifies itself with {@link #PLUGIN_KEY}, and every actor
 * Villagers owns carries an owner key in that namespace (see {@link VillageBedOwnerKey}).</p>
 */
public final class VillagerOwnership {
    /** Owner-key namespace and plugin key value shared by every Villagers-owned actor. */
    public static final String OWNER_NAMESPACE = "epicai-villagers";

    /** The submitter identity on every Core request Villagers makes. */
    public static final PluginKey PLUGIN_KEY = new PluginKey(OWNER_NAMESPACE);

    private VillagerOwnership() {
    }

    /**
     * Reports whether an owner key belongs to Villagers' lifecycle namespace.
     *
     * @param ownerKey Core owner key, possibly null
     * @return true only for the {@link #OWNER_NAMESPACE} namespace
     */
    public static boolean owns(final OwnerKey ownerKey) {
        return ownerKey != null && OWNER_NAMESPACE.equals(ownerKey.namespace());
    }
}
