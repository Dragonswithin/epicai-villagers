package ai.epic.villagers.role;

import ai.epic.villagers.api.VillagerDisposition;

/**
 * How a character's dispositions (Villagers API 2.5) change Villagers' behavior, as pure functions;
 * at {@link VillagerDisposition#NEUTRAL} every one returns the behavior without dispositions.
 *
 * <p>{@code VillagerGifts} asks {@link #neighbourShare} how much a giver hands a needy neighbour,
 * {@code VillagerRequestPolicy} asks {@link #playerFoodFloor} how much food a resident keeps back
 * from a player's give request, and {@code VillagerPlayerGreetings} asks {@link #greetingTicks} how
 * long a greeting lasts. Bukkit-free.</p>
 */
public final class VillagerDispositionEffects {
    private VillagerDispositionEffects() {
    }

    /**
     * How many of an item a giver hands a needy neighbour.
     *
     * @param spare what its role and needs let it spare without dispositions
     * @param food whether the item is food
     * @param foodCarried all the food the giver carries, every kind together
     * @param generosity its {@link VillagerDisposition#GENEROSITY}
     * @return below neutral, {@code spare} scaled down to nothing at 0.0; above neutral, for food,
     *     {@code spare} plus a share, growing to all of it at 1.0, of the food it would otherwise
     *     keep above {@link VillagerNeedsPolicy#FOOD_NEEDED}; other items stay at {@code spare}
     */
    public static int neighbourShare(final int spare, final boolean food, final int foodCarried, final double generosity) {
        final double g = clamp(generosity);
        if (g <= VillagerDisposition.NEUTRAL) {
            return (int) Math.floor(spare * g / VillagerDisposition.NEUTRAL + 1.0E-9D);
        }
        if (!food) {
            return spare;
        }
        final int kept = Math.max(0, foodCarried - VillagerNeedsPolicy.FOOD_NEEDED - spare);
        return spare + (int) Math.round((g - VillagerDisposition.NEUTRAL) / VillagerDisposition.NEUTRAL * kept);
    }

    /**
     * How much food a resident keeps back when a player asks it to give food.
     *
     * @param generosity its {@link VillagerDisposition#GENEROSITY}
     * @return {@link VillagerNeedsPolicy#FOOD_NEEDED} at neutral and above, rising to
     *     {@link VillagerNeedsPolicy#FOOD_WANTED} at 0.0
     */
    public static int playerFoodFloor(final double generosity) {
        final double g = clamp(generosity);
        if (g >= VillagerDisposition.NEUTRAL) {
            return VillagerNeedsPolicy.FOOD_NEEDED;
        }
        final int span = VillagerNeedsPolicy.FOOD_WANTED - VillagerNeedsPolicy.FOOD_NEEDED;
        return VillagerNeedsPolicy.FOOD_NEEDED + (int) Math.round((VillagerDisposition.NEUTRAL - g) / VillagerDisposition.NEUTRAL * span);
    }

    /**
     * How long a greeting lasts.
     *
     * @param configuredTicks the operator's {@code greetings.hold-ticks}
     * @param sociability the resident's {@link VillagerDisposition#SOCIABILITY}
     * @param maximumTicks the longest greeting allowed
     * @return the configured length times twice the sociability, 0 meaning no greeting, at most
     *     {@code maximumTicks}
     */
    public static int greetingTicks(final int configuredTicks, final double sociability, final int maximumTicks) {
        return (int) Math.min(maximumTicks, Math.round(configuredTicks * clamp(sociability) / VillagerDisposition.NEUTRAL));
    }

    /** Only complete recognition establishing unfamiliarity may change the initial greeting for TRUST. */
    public static int unfamiliarGreetingTicks(final int usualTicks,final double trust,final int maximumTicks) {
        return (int)Math.min(maximumTicks,Math.round(usualTicks*clamp(trust)/VillagerDisposition.NEUTRAL));
    }

    /** Existing optional leisure chance, scaled by diligence; never affects mandatory work admission. */
    public static double leisureChance(final double usual, final double diligence) {
        return Math.min(1.0D,Math.max(0.0D,usual)*(1.0D-clamp(diligence))/VillagerDisposition.NEUTRAL);
    }

    private static double clamp(final double value) {
        return Double.isFinite(value) ? Math.max(0.0D, Math.min(1.0D, value)) : VillagerDisposition.NEUTRAL;
    }
}
