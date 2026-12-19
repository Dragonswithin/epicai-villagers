package ai.epic.villagers.behavior;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorConduct;
import ai.epic.core.api.capability.ActorHealing;
import ai.epic.core.api.capability.ActorThreatResponse;
import ai.epic.core.api.capability.ActorWeaponChoice;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemSpec;
import ai.epic.villagers.role.VillagerGuardKit;
import java.util.List;
import ai.epic.core.api.capability.HungerMode;
import ai.epic.core.api.capability.MobTargeting;
import ai.epic.core.api.capability.ThreatReaction;
import ai.epic.core.api.capability.ThreatRefuge;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerConductPolicy}: guards fight mobs; everyone else flees and panics
 * rather than fighting when cornered; every resident runs a player's hunger; no
 * resident answers a player's strike itself;
 * nobody collides; and mobs hunt every resident as a player by default.
 */
final class VillagerConductPolicyTest {
    @Test
    void guardRolesFightAndOtherRolesFleeWithoutColliding() {
        final ActorConduct guard = VillagerConductPolicy.spawnConduct("town_guard");
        final ActorConduct baker = VillagerConductPolicy.spawnConduct("baker");

        assertEquals(ThreatReaction.GUARD, guard.threatResponse().reaction());
        assertEquals(ThreatReaction.FLEE, baker.threatResponse().reaction());
        assertFalse(guard.threatResponse().answerPlayerStrikes());
        assertFalse(baker.threatResponse().answerPlayerStrikes());
        assertFalse(baker.threatResponse().fightsWhenCornered());
        assertTrue(guard.threatResponse().fightsWhenCornered());
        assertEquals(0.5D, VillagerConductPolicy.healing("town_guard").emergencyHealthFraction());
        assertEquals(ActorHealing.NONE, VillagerConductPolicy.healing("baker"));
        assertEquals(
            VillagerGuardKit.CARRIED_WEAPONS.stream().map(ItemSpec::of).toList(),
            VillagerConductPolicy.weaponChoice("town_guard").carriedWeapons()
        );
        assertEquals(ActorWeaponChoice.HELD, VillagerConductPolicy.weaponChoice("baker"));
        assertEquals(VillagerConductPolicy.REFUGES, guard.threatResponse().refuges());
        assertEquals(ThreatRefuge.RALLY, guard.threatResponse().refuges().getFirst());
        assertFalse(guard.collidable());
        assertEquals(HungerMode.PLAYER_PARITY, guard.hunger());
        assertEquals(ActorConduct.DEFAULT.possessable(), guard.possessable());
        assertEquals(MobTargeting.AS_PLAYER, guard.mobTargeting());
        assertEquals(MobTargeting.AS_PLAYER, baker.mobTargeting());
        assertEquals(
            new ActorConduct(
                ActorConduct.DEFAULT.collidable(), ActorConduct.DEFAULT.damageability(), ActorConduct.DEFAULT.reflexes(),
                new ActorThreatResponse(
                    ThreatReaction.FLEE, VillagerConductPolicy.REFUGES,
                    ActorConduct.DEFAULT.threatResponse().retreatHealthFraction(), false, false
                ), HungerMode.PLAYER_PARITY,
                ActorConduct.DEFAULT.possessable(),
                MobTargeting.AS_PLAYER
            ),
            baker
        );
    }
}
