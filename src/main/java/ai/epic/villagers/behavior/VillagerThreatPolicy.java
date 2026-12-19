package ai.epic.villagers.behavior;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.VisibleEntityFact;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Decides which seen entities village guards are sent at, and how many guards each one takes.
 *
 * <p>Core's sighted hostile mobs and players the village holds hostile are threats. For an
 * Enderman, the lookout requires a current, observed target belonging to the protected village. Each threat needs {@link #guardsNeeded} guards: two for the
 * raid's heavy hitters (ravager, evoker, vindicator, witch) and for a hostile player, one for
 * everything else. Some hostile mobs are never sent for: a creeper's fuse would blow up the
 * guard and the houses around it, a warden is beyond any village guard, and flying or
 * shelled mobs (ghast, phantom, shulker, blaze, breeze) are out of a guard's reach. A guard that
 * one of them attacks still answers on its own through Core's threat response. Keyed by Paper
 * entity type keys such as {@code minecraft:zombie}. Bukkit-free.</p>
 */
public final class VillagerThreatPolicy {
    /** Entity type key Core's scene reports for a player. */
    public static final String PLAYER_TYPE = "minecraft:player";

    private static final Set<String> NOT_SENT_FOR = Set.of(
        "minecraft:creeper",
        "minecraft:warden",
        "minecraft:ghast",
        "minecraft:phantom",
        "minecraft:shulker",
        "minecraft:blaze",
        "minecraft:breeze"
    );

    private static final Map<String, Integer> HEAVY = Map.of(
        "minecraft:ravager", 2,
        "minecraft:evoker", 2,
        "minecraft:vindicator", 2,
        "minecraft:witch", 2,
        PLAYER_TYPE, 2
    );

    private VillagerThreatPolicy() {
    }

    /**
     * Reports whether guards are sent at a seen entity of this type.
     *
     * @param entityTypeKey Paper entity type key
     * @param hostile Core's {@code hostile} scene trait
     * @param hostilePlayer whether the entity is a player the village holds hostile
     * @return true for a hostile mob guards can reach, or a hostile player
     */
    public static boolean isThreat(final String entityTypeKey, final boolean hostile, final boolean hostilePlayer) {
        if (PLAYER_TYPE.equals(entityTypeKey)) {
            return hostilePlayer;
        }
        return hostile && !entityTypeKey.equals("minecraft:enderman") && !NOT_SENT_FOR.contains(entityTypeKey);
    }

    /**
     * Judges the bounded visible entity. A neutral Enderman requires an actual current focus on
     * this observer or a separately observed resident of the protected village. Unobserved and
     * unrelated targets cannot be classified from species or proximity.
     * @param fact original Core observation
     * @param hostilePlayer whether this particular player is a known enemy
     * @param protectedActor which actual observed actor identities this lookout protects
     * @return whether to dispatch a guard for this sighting
     */
    public static boolean isThreat(
        final VisibleEntityFact fact, final boolean hostilePlayer, final Predicate<ActorId> protectedActor
    ) {
        if (fact.entityTypeKey().equals("minecraft:enderman")) {
            return fact.endermanFocus().actor().filter(protectedActor).isPresent();
        }
        return isThreat(fact.entityTypeKey(), Boolean.parseBoolean(fact.traits().get("hostile")), hostilePlayer);
    }

    /**
     * Returns how many guards a threat of this type takes.
     *
     * @param entityTypeKey Paper entity type key
     * @return 2 for heavy raiders and hostile players, otherwise 1
     */
    public static int guardsNeeded(final String entityTypeKey) {
        return HEAVY.getOrDefault(entityTypeKey, 1);
    }
}
