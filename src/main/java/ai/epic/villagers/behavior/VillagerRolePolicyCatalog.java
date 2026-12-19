package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.core.VillagerCoreContract;
import ai.epic.villagers.role.VillagerLivestockKind;
import ai.epic.villagers.role.VillagerRoleKey;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Classifies village roles and maps each to the Core capabilities its behavior uses.
 *
 * <p>Core no longer has execution profiles; the only policy that remains role-specific is
 * whether the role patrols, which physical work it asks Core for, and the rhythm family it
 * draws from. Crop farmers ({@link #isCropFarmerRole}) tend village fields and foresters
 * ({@link #isForesterRole}) fell and replant the trees around the village, through Core's world
 * actions, pickups, and container transfers, whenever the operator's world-action gates are
 * open; livestock keepers ({@link #isLivestockRole}: shepherds, ranchers, swineherds, and weavers, who only
 * shear) shear and
 * breed their herds through Core's entity interactions when Villagers' {@code livestock.enabled}
 * setting is on; until then, and for every other role, residents visit village features.</p>
 */
public final class VillagerRolePolicyCatalog {
    private static final Set<String> FARMER_ROLES = Set.of(
        "farmer",
        "field_laborer",
        "rancher",
        "shepherd",
        "swineherd",
        "stablemaster"
    );
    private static final Set<String> GUARD_ROLES = Set.of(
        "guard",
        "town_guard",
        "guard_captain",
        "watchman",
        "knight",
        "squire",
        "mercenary",
        "warden",
        "jailor",
        "executioner",
        "bailiff",
        "sheriff"
    );
    private static final Set<String> CROP_FARMER_ROLES = Set.of("farmer", "field_laborer");
    private static final Set<ActorCapability> FIELD_WORK = Set.copyOf(EnumSet.of(
        ActorCapability.ITEM_ON_BLOCK_USE,
        ActorCapability.BLOCK_BREAKING,
        ActorCapability.ITEM_PICKUP,
        ActorCapability.CONTAINER_ACCESS
    ));
    private static final Set<ActorCapability> HERD_WORK = Set.copyOf(EnumSet.of(
        ActorCapability.ENTITY_INTERACTION,
        ActorCapability.ITEM_PICKUP,
        ActorCapability.CONTAINER_ACCESS
    ));
    private static final Set<ActorCapability> FOREST_WORK = Set.copyOf(EnumSet.of(
        ActorCapability.BLOCK_BREAKING,
        ActorCapability.ITEM_ON_BLOCK_USE,
        ActorCapability.ITEM_PICKUP
    ));

    private VillagerRolePolicyCatalog() {
    }

    /**
     * Reports whether a role works fields or livestock.
     *
     * @param roleId profession identifier, possibly null
     * @return true for the farmer family
     */
    public static boolean isFarmerRole(final String roleId) {
        return FARMER_ROLES.contains(normalizeRole(roleId));
    }

    /**
     * Reports whether a role harvests and replants village crop fields.
     *
     * @param roleId profession identifier, possibly null
     * @return true for {@code farmer} and {@code field_laborer}
     */
    public static boolean isCropFarmerRole(final String roleId) {
        return CROP_FARMER_ROLES.contains(normalizeRole(roleId));
    }

    /**
     * Reports whether a role keeps village livestock.
     *
     * @param roleId profession identifier, possibly null
     * @return true for {@code shepherd}, {@code rancher}, {@code swineherd}, and {@code weaver}, which shears sheep
     */
    public static boolean isLivestockRole(final String roleId) {
        return VillagerLivestockKind.keptBy(normalizeRole(roleId)).isPresent();
    }

    /**
     * Reports whether a role is exactly the literal farmer.
     *
     * @param roleId profession identifier, possibly null
     * @return true only for {@code farmer}
     */
    public static boolean isLiteralFarmer(final String roleId) {
        return "farmer".equals(normalizeRole(roleId));
    }

    /**
     * Reports whether a role fells and replants trees.
     *
     * @param roleId profession identifier, possibly null
     * @return true for {@code forester}
     */
    public static boolean isForesterRole(final String roleId) {
        return "forester".equals(normalizeRole(roleId));
    }

    /**
     * Reports whether a role stands guard shifts.
     *
     * @param roleId profession identifier, possibly null
     * @return true for the guard family
     */
    public static boolean isGuardRole(final String roleId) {
        return GUARD_ROLES.contains(normalizeRole(roleId));
    }

    /**
     * Plans behavior for one role and rhythm.
     *
     * @param role village role
     * @param scheduleKind named rhythm
     * @return the immutable plan
     */
    public static VillagerBehaviorPlan plan(
        final VillagerRoleKey role,
        final VillagerScheduleKind scheduleKind
    ) {
        final Set<ActorCapability> work;
        if (isCropFarmerRole(role.value())) {
            work = FIELD_WORK;
        } else if (isLivestockRole(role.value())) {
            work = HERD_WORK;
        } else if (isForesterRole(role.value())) {
            work = FOREST_WORK;
        } else {
            work = Set.of();
        }
        return new VillagerBehaviorPlan(
            role,
            scheduleKind,
            VillagerScheduleCatalog.window(scheduleKind),
            isGuardRole(role.value()),
            VillagerCoreContract.REQUIRED_CAPABILITIES,
            work
        );
    }

    private static String normalizeRole(final String roleId) {
        return roleId == null ? "" : roleId.trim().toLowerCase(Locale.ROOT);
    }
}
