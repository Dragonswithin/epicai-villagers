package ai.epic.villagers.behavior;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerRoleKey;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerRolePolicyCatalog} role families and plans. */
final class VillagerRolePolicyCatalogTest {
    @Test
    void classifiesFarmerForesterAndGuardFamilies() {
        assertTrue(VillagerRolePolicyCatalog.isFarmerRole("Shepherd"));
        assertTrue(VillagerRolePolicyCatalog.isLiteralFarmer("farmer"));
        assertFalse(VillagerRolePolicyCatalog.isLiteralFarmer("shepherd"));
        assertTrue(VillagerRolePolicyCatalog.isForesterRole("Forester"));
        assertFalse(VillagerRolePolicyCatalog.isForesterRole("lumberjack"), "no other spelling of forester is kept");
        assertTrue(VillagerRolePolicyCatalog.isGuardRole("town_guard"));
        assertFalse(VillagerRolePolicyCatalog.isGuardRole("baker"));
        assertFalse(VillagerRolePolicyCatalog.isGuardRole(null));
    }

    @Test
    void plansCarryWindowPatrolAndWorkCapabilities() {
        final VillagerBehaviorPlan guard = VillagerRolePolicyCatalog.plan(
            new VillagerRoleKey("guard"), VillagerScheduleKind.NIGHT_GUARD
        );
        final VillagerBehaviorPlan farmer = VillagerRolePolicyCatalog.plan(
            new VillagerRoleKey("farmer"), VillagerScheduleKind.EARLY_RISER
        );
        final VillagerBehaviorPlan forester = VillagerRolePolicyCatalog.plan(
            new VillagerRoleKey("forester"), VillagerScheduleKind.STANDARD
        );

        assertTrue(guard.villagePathPatrol());
        assertEquals(VillagerScheduleCatalog.window(VillagerScheduleKind.NIGHT_GUARD), guard.dailyWindow());
        assertTrue(guard.workCapabilities().isEmpty());
        assertFalse(farmer.villagePathPatrol());
        assertTrue(farmer.workCapabilities().contains(ActorCapability.ITEM_ON_BLOCK_USE));
        assertTrue(farmer.workCapabilities().contains(ActorCapability.ITEM_PICKUP));
        assertTrue(VillagerRolePolicyCatalog.isCropFarmerRole("field_laborer"));
        assertFalse(VillagerRolePolicyCatalog.isCropFarmerRole("shepherd"));
        assertTrue(forester.workCapabilities().contains(ActorCapability.BLOCK_BREAKING));
        assertTrue(farmer.requiredCapabilities().contains(ActorCapability.LOCAL_NAVIGATION));
        assertTrue(VillagerRolePolicyCatalog.isLivestockRole("Shepherd"));
        assertTrue(VillagerRolePolicyCatalog.isLivestockRole("weaver"), "a weaver keeps sheep to shear them");
        assertFalse(VillagerRolePolicyCatalog.isLivestockRole("stablemaster"));
        assertEquals(Set.of(ActorCapability.ENTITY_INTERACTION, ActorCapability.ITEM_PICKUP, ActorCapability.CONTAINER_ACCESS),
            VillagerRolePolicyCatalog.plan(new VillagerRoleKey("swineherd"), VillagerScheduleKind.STANDARD).workCapabilities());
        assertTrue(VillagerRolePolicyCatalog.plan(new VillagerRoleKey("stablemaster"), VillagerScheduleKind.STANDARD)
            .workCapabilities().isEmpty());
    }
}
