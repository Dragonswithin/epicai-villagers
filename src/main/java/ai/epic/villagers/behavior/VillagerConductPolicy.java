package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorConduct;
import ai.epic.core.api.capability.ActorHealing;
import ai.epic.core.api.capability.ActorWeaponChoice;
import ai.epic.core.api.inventory.ItemSpec;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.core.api.capability.ActorThreatResponse;
import ai.epic.core.api.capability.HungerMode;
import ai.epic.core.api.capability.MobTargeting;
import ai.epic.core.api.capability.ThreatReaction;
import ai.epic.core.api.capability.ThreatRefuge;
import java.util.List;

/**
 * Chooses the Core conduct each Villagers role spawns with and is reconciled to.
 *
 * <p>Every resident passes through other bodies (Core's noncolliding default; Villagers turns
 * collision on only for the length of a fight), may be hurt by anything as a living villager
 * can, and keeps every survival reflex. Guard roles answer a threat by closing on it and
 * striking with the held weapon ({@link ThreatReaction#GUARD}), retreating at Core's default
 * quarter health. No resident answers a player's strike itself
 * ({@code withPlayerStrikesAnswered(false)}, Core API 2.71): a struck resident only wakes, neither
 * fleeing nor, cornered, fighting back, and Villagers sends guards at a player once the village
 * holds that player hostile, so a mis-click brings a warning rather than a fight (the maintainer,
 * 2026-10-19). A resident other than a guard never fights when cornered
 * ({@code withCorneredFight(false)}, Core API 2.74): with no refuge it panics and runs, as a
 * vanilla villager does; a guard still fights cornered. Every resident flees first to the rally
 * point Villagers sets while its village is alarmed ({@link ThreatRefuge#RALLY}, Core API 2.81;
 * in a raid residents and wounded guards gather inside the village's gather
 * building), then to Core's default refuges in their order; with no rally point set the rally
 * refuge is skipped. Every resident runs a player's hunger ({@link HungerMode#PLAYER_PARITY}; the maintainer,
 * 2026-10-20), so it regenerates from the bread it carries as a player does. Every resident is hunted as a player is
 * by default ({@link #DEFAULT_MOB_TARGETING}, {@link MobTargeting#AS_PLAYER}, Core API 2.91; the maintainer,
 * 2026-10-23: strays and skeletons, which hunt players but not villagers, never closed in on a
 * village); the operator's {@code residents.mob-targeting} may choose the vanilla villager's
 * targeting instead ({@link MobTargeting#AS_VILLAGER}, Core API 2.70), and reconciliation brings
 * every resident to the chosen mode. A guard heals
 * mid-fight at {@link #GUARD_EMERGENCY_HEALTH_FRACTION} of its health with any golden apples or
 * healing potion it carries ({@link ActorHealing}, Core API 2.77), above its quarter-health
 * retreat; other residents do not. A guard fights with the best sword it carries and its shield up
 * close and takes the best carried crossbow or bow into its main hand at Core's default range band
 * ({@link ActorWeaponChoice}, Core API 2.73), as a player swaps from the hotbar. Swords are
 * chosen too, so a guard whose crossbow is in hand takes a sword back from its pack once a target
 * is inside the band; with only the crossbow chosen, guards kept shooting while vindicators walked
 * up (live raid, 2026-10-20). Villagers supplies none of these. Other residents
 * keep what they hold. Bukkit-free.</p>
 */
public final class VillagerConductPolicy {
    /** How mobs treat a resident unless the operator chooses otherwise: as they treat a player. */
    public static final MobTargeting DEFAULT_MOB_TARGETING = MobTargeting.AS_PLAYER;
    /** Fraction of maximum health at or below which a fighting guard eats a golden apple. */
    public static final double GUARD_EMERGENCY_HEALTH_FRACTION = 0.5D;
    /** Refuges every resident tries in order: the rally point when set, then Core's defaults. */
    public static final List<ThreatRefuge> REFUGES = List.of(
        ThreatRefuge.RALLY, ThreatRefuge.SHELTER, ThreatRefuge.GUARD, ThreatRefuge.DISTANCE
    );

    private VillagerConductPolicy() {
    }

    /**
     * Returns how a role chooses its weapon by distance.
     *
     * @param professionId profession identifier
     * @return for guard roles, the best carried sword up close and the best carried ranged weapon
     *     at Core's default band ({@link VillagerGuardKit#CARRIED_WEAPONS}); otherwise the held item
     */
    public static ActorWeaponChoice weaponChoice(final String professionId) {
        return VillagerRolePolicyCatalog.isGuardRole(professionId)
            ? ActorWeaponChoice.HELD.withCarriedWeapons(VillagerGuardKit.CARRIED_WEAPONS.stream().map(ItemSpec::of).toList())
            : ActorWeaponChoice.HELD;
    }

    /**
     * Returns the emergency healing for a role.
     *
     * @param professionId profession identifier
     * @return healing at half health for guard roles, none otherwise
     */
    public static ActorHealing healing(final String professionId) {
        return VillagerRolePolicyCatalog.isGuardRole(professionId)
            ? new ActorHealing(GUARD_EMERGENCY_HEALTH_FRACTION)
            : ActorHealing.NONE;
    }

    /**
     * Returns the threat response for a role.
     *
     * @param professionId profession identifier
     * @return the guard reaction for guard roles; otherwise Core's flee default that panics
     *     rather than fighting when cornered; both flee to the rally point first and leave player
     *     strikes to Villagers
     */
    public static ActorThreatResponse threatResponse(final String professionId) {
        final ActorThreatResponse response = VillagerRolePolicyCatalog.isGuardRole(professionId)
            ? ActorThreatResponse.DEFAULT.withReaction(ThreatReaction.GUARD)
            : ActorThreatResponse.DEFAULT.withCorneredFight(false);
        return new ActorThreatResponse(
            response.reaction(), REFUGES, response.retreatHealthFraction(), false, response.fightsWhenCornered()
        );
    }

    /**
     * Returns the hunger mode for a role.
     *
     * @param professionId profession identifier
     * @return player hunger for every role, so a resident heals from the food it carries
     */
    public static HungerMode hungerMode(final String professionId) {
        return HungerMode.PLAYER_PARITY;
    }

    /**
     * Returns the conduct a resident of a role spawns with.
     *
     * @param professionId profession identifier
     * @return noncolliding, damageable conduct with every reflex, the role's threat response and
     *     hunger mode, and the default mob targeting, which reconciliation replaces with the
     *     operator's choice
     */
    public static ActorConduct spawnConduct(final String professionId) {
        return new ActorConduct(
            ActorConduct.DEFAULT.collidable(),
            ActorConduct.DEFAULT.damageability(),
            ActorConduct.DEFAULT.reflexes(),
            threatResponse(professionId),
            hungerMode(professionId),
            ActorConduct.DEFAULT.possessable(),
            DEFAULT_MOB_TARGETING
        );
    }
}
