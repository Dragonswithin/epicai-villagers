package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.core.api.actor.ActorId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRequestPolicy} and {@link VillagerRequestSettings}: the operator's
 * switch, the resident's state and the player's reach in their documented order; consent that must
 * name the player and exactly the player's lines; a resident giving only what it carries beyond what
 * its role keeps; a fight only at a living hostile mob in sight; and the bundled enabled kinds.
 */
final class VillagerRequestPolicyTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final PluginKey OTHER = new PluginKey("other-plugin");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey SWORD = new ItemKey("minecraft:iron_sword");

    private final VillagerRequestPolicy policy = new VillagerRequestPolicy(VillagerRequestSettings.DEFAULTS);

    @Test
    void theSwitchAndTheResidentsStateComeBeforeThePlayer() {
        assertEquals("kind_disabled", this.code(VillagerRequestKind.FIGHT, state(), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals(Optional.empty(), this.policy.standing(VillagerRequestKind.FOLLOW, MINDS, state(), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("asleep", this.code(VillagerRequestKind.FOLLOW, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.SLEEPING, false, true, VillagerOccupation.RESTING, false, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.OFFLINE));
        assertEquals("on_duty", this.code(VillagerRequestKind.FOLLOW, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, true, false, VillagerOccupation.PATROLLING, false, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        // "Anything while awake". On its walk home it is judged as in its working day; only its night refuses.
        for (VillagerRequestKind kind : List.of(VillagerRequestKind.TRADE, VillagerRequestKind.HIRE, VillagerRequestKind.FOLLOW)) {
            assertEquals(Optional.empty(), this.policy.standing(kind, MINDS, new VillagerRequestPolicy.ResidentState(
                VillagerDailyPhase.RETURNING_HOME, false, false, VillagerOccupation.IDLE, false, Optional.empty(), Optional.empty(), false, false,
                false
            ), VillagerRequestPolicy.PlayerReach.NEAR), kind + " on its walk home");
        }
        assertEquals("resting", this.code(VillagerRequestKind.TRADE, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.SLEEPING, false, false, VillagerOccupation.WALKING_HOME, false, Optional.empty(), Optional.empty(), false,
            false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "in its night, on its way to its bed");
        // a guest refuses in its night too, even before a straw bed is available.
        assertEquals("resting", this.code(VillagerRequestKind.TRADE, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.SLEEPING, false, false, VillagerOccupation.RESTING, false, Optional.empty(), Optional.empty(), false, false,
            false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "a bedless guest refuses in its night too");
        assertEquals("asleep", this.code(VillagerRequestKind.TRADE, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.SLEEPING, false, true, VillagerOccupation.RESTING, false, Optional.empty(), Optional.empty(), false, false,
            false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "in a bed, guest or not");
        assertEquals("village_alarmed", this.code(VillagerRequestKind.TRADE, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.RETURNING_HOME, false, false, VillagerOccupation.IDLE, true, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "an alarm still refuses it on its walk home");
        assertEquals(Optional.empty(), this.policy.standing(VillagerRequestKind.HIRE, MINDS, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, true, false, VillagerOccupation.PATROLLING, false, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "a guard on its watch may be hired; the hire rule says for what");
        assertEquals("village_alarmed", this.code(VillagerRequestKind.HIRE, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, true, false, VillagerOccupation.PATROLLING, true, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR), "not while its village is alarmed");
        assertEquals("fleeing", this.code(VillagerRequestKind.STAY, occupied(VillagerOccupation.FLEEING), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("fighting", this.code(VillagerRequestKind.STAY, occupied(VillagerOccupation.FIGHTING), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals(Optional.empty(), this.policy.standing(VillagerRequestKind.FOLLOW, MINDS, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.FIGHTING, false, Optional.empty(), Optional.of(MINDS), true, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("village_alarmed", this.code(VillagerRequestKind.STAY, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.SHELTERING, true, Optional.empty(), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("resident_engaged", this.code(VillagerRequestKind.STAY, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.ENGAGED, false, Optional.of(OTHER), Optional.empty(), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("resident_requested", this.code(VillagerRequestKind.STAY, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.IDLE, false, Optional.empty(), Optional.of(OTHER), false, false, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("request_committing", this.code(VillagerRequestKind.STAY, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.IDLE, false, Optional.empty(), Optional.of(MINDS), false, true, false
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("resident_busy", this.code(VillagerRequestKind.STAY, new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, VillagerOccupation.IDLE, false, Optional.empty(), Optional.empty(), false, false, true
        ), VillagerRequestPolicy.PlayerReach.NEAR));
        assertEquals("player_not_online", this.code(VillagerRequestKind.STAY, state(), VillagerRequestPolicy.PlayerReach.OFFLINE));
        assertEquals("player_too_far", this.code(VillagerRequestKind.STAY, state(), VillagerRequestPolicy.PlayerReach.FAR));
    }

    @Test
    void aTakeOrTradeThePlayerCannotPayIsRefusedAtSubmit() {
        // Minds, 2026-11-14: a take from PoorBot, who carried none of the items, was accepted and only expired 30 s later.
        final List<ExchangeLine> bread = List.of(new ExchangeLine(BREAD, 2));
        final VillagerRequestAction take = new VillagerRequestAction.Take(bread);
        final VillagerRequestAction trade = new VillagerRequestAction.Trade(List.of(new ExchangeLine(new ItemKey("minecraft:stick"), 1)), bread);
        assertEquals(VillagerRequestPolicy.PLAYER_LACKS_ITEMS,
            VillagerRequestPolicy.playerCarries(take, Optional.of(Map.of(BREAD, 1))).orElseThrow().code());
        assertEquals(VillagerRequestPolicy.PLAYER_LACKS_ITEMS, VillagerRequestPolicy.playerCarries(trade, Optional.of(Map.of())).orElseThrow().code());
        assertTrue(VillagerRequestPolicy.playerCarries(take, Optional.of(Map.of(BREAD, 2))).isEmpty());
        assertTrue(VillagerRequestPolicy.playerCarries(take, Optional.empty()).isEmpty(), "pockets not read: the exchange decides");
        assertTrue(VillagerRequestPolicy.playerCarries(new VillagerRequestAction.Give(bread), Optional.of(Map.of())).isEmpty(),
            "a give takes nothing from the player");
    }



    @Test
    void aResidentGivesOnlyWhatItCarriesBeyondWhatItsRoleKeeps() {
        final Map<ItemKey, Integer> carried = Map.of(BREAD, 10, SWORD, 1);

        assertTrue(VillagerRequestPolicy.spares(List.of(new ExchangeLine(BREAD, 6)), carried, "baker", 4).isEmpty());
        assertTrue(VillagerRequestPolicy.spares(List.of(new ExchangeLine(SWORD, 1)), carried, "baker", 4).isEmpty());
        assertEquals("item_needed",
            VillagerRequestPolicy.spares(List.of(new ExchangeLine(BREAD, 7)), carried, "baker", 4).orElseThrow().code());
        assertEquals("item_not_carried",
            VillagerRequestPolicy.spares(List.of(new ExchangeLine(BREAD, 11)), carried, "baker", 4).orElseThrow().code());
        assertEquals("item_needed",
            VillagerRequestPolicy.spares(List.of(new ExchangeLine(SWORD, 1)), carried, "guard", 4).orElseThrow().code());
        assertEquals("item_needed", VillagerRequestPolicy.spares(List.of(new ExchangeLine(BREAD, 6)), carried, "baker",
            ai.epic.villagers.role.VillagerDispositionEffects.playerFoodFloor(0.0D)).orElseThrow().code());
        assertEquals(16, ai.epic.villagers.role.VillagerDispositionEffects.playerFoodFloor(0.0D));
        assertEquals(4, ai.epic.villagers.role.VillagerDispositionEffects.playerFoodFloor(0.9D));
    }

    @Test
    void aFightIsOnlyAtALivingHostileMobInSight() {
        final UUID zombie = UUID.randomUUID();
        final UUID cow = UUID.randomUUID();
        final UUID creeper = UUID.randomUUID();
        final UUID player = UUID.randomUUID();
        final UUID resident = UUID.randomUUID();
        final List<VisibleEntityFact> seen = List.of(
            FakePerception.entity(zombie, "minecraft:zombie", true, 5.0D, 0.0D),
            FakePerception.entity(cow, "minecraft:cow", false, 5.0D, 0.0D),
            FakePerception.entity(creeper, "minecraft:creeper", true, 5.0D, 0.0D),
            FakePerception.entity(player, "minecraft:player", false, 5.0D, 0.0D),
            new VisibleEntityFact(resident, Optional.of(ActorId.random()), "minecraft:mannequin",
                VillagerCoreApiFixture.position(5.0D, 64.0D, 0.0D), Optional.empty(), Map.of("living", "true"), false)
        );

        assertTrue(VillagerRequestPolicy.fightTarget(zombie, seen).isEmpty());
        assertEquals("target_not_visible", VillagerRequestPolicy.fightTarget(UUID.randomUUID(), seen).orElseThrow().code());
        assertEquals("target_not_hostile", VillagerRequestPolicy.fightTarget(cow, seen).orElseThrow().code());
        assertEquals("target_not_hostile", VillagerRequestPolicy.fightTarget(creeper, seen).orElseThrow().code());
        assertEquals("target_is_player", VillagerRequestPolicy.fightTarget(player, seen).orElseThrow().code());
        assertEquals("target_is_actor", VillagerRequestPolicy.fightTarget(resident, seen).orElseThrow().code());
    }

    @Test
    void theBundledSettingsLeaveTakeFightAndDefendOff() {
        assertEquals(java.util.Set.of(VillagerRequestKind.FOLLOW, VillagerRequestKind.STAY, VillagerRequestKind.COME_HERE,
            VillagerRequestKind.GO_TO, VillagerRequestKind.GIVE, VillagerRequestKind.TRADE, VillagerRequestKind.LEAD,
            VillagerRequestKind.SELL_FROM_STORE, VillagerRequestKind.CRAFT_TO_ORDER,
            VillagerRequestKind.HIRE, VillagerRequestKind.PLANT, VillagerRequestKind.PLACE), VillagerRequestSettings.DEFAULTS.enabledKinds());
        final List<String> unknown = new java.util.ArrayList<>();
        assertEquals(java.util.Set.of(VillagerRequestKind.COME_HERE, VillagerRequestKind.DEFEND),
            VillagerRequestSettings.parse(List.of("come-here", " DEFEND ", "dance"), unknown::add).enabledKinds());
        assertEquals(List.of("dance"), unknown);
    }

    private String code(
        final VillagerRequestKind kind,
        final VillagerRequestPolicy.ResidentState resident,
        final VillagerRequestPolicy.PlayerReach reach
    ) {
        return this.policy.standing(kind, MINDS, resident, reach).orElseThrow().code();
    }

    private static VillagerRequestPolicy.ResidentState state() {
        return occupied(VillagerOccupation.IDLE);
    }

    private static VillagerRequestPolicy.ResidentState occupied(final VillagerOccupation occupation) {
        return new VillagerRequestPolicy.ResidentState(
            VillagerDailyPhase.ACTIVE, false, false, occupation, false, Optional.empty(), Optional.empty(), false, false, false
        );
    }
}
