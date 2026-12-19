package ai.epic.villagers.role;

import java.util.List;

/**
 * Stable built-in role identifiers owned by the EpicAI Villagers behavior pack.
 *
 * <p>These are the roles with dedicated behavior policy; the population identity policy
 * assigns a wider rotation of ordinary village professions that share the default behavior.</p>
 */
public final class VillagerRoleCatalog {
    /** Field worker; its crop work loop waits on Core world actions. */
    public static final VillagerRoleKey FARMER = new VillagerRoleKey("farmer");
    /** Tree worker; its felling loop waits on Core world actions. */
    public static final VillagerRoleKey FORESTER = new VillagerRoleKey("forester");
    /** Ordinary resident role with no dedicated work loop yet. */
    public static final VillagerRoleKey MINER = new VillagerRoleKey("miner");
    /** Armed resident that patrols the village on a day or night shift. */
    public static final VillagerRoleKey GUARD = new VillagerRoleKey("guard");

    private static final List<VillagerRoleKey> BUILT_IN_ROLES = List.of(
        FARMER,
        FORESTER,
        MINER,
        GUARD
    );

    private VillagerRoleCatalog() {
    }

    /** @return the built-in roles registered as behavior definitions */
    public static List<VillagerRoleKey> builtInRoles() {
        return BUILT_IN_ROLES;
    }
}
