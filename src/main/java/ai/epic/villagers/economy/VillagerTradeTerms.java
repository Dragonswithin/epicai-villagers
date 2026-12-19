package ai.epic.villagers.economy;

import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.villagers.api.VillagerDisposition;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * The ten factors by which a resident prices a trade, read from Core's economy settings ({@code economy.factors.villagers.*};
 * "Everything in Core": every factor that scales a price lives in Core's config, and a plugin still
 * applies its own). Villagers holds no default for any of them: a snapshot that lacks one gives no terms, and no priced
 * trade is made ({@link #read}).
 *
 * @param needFactor a received item that fills a need counts this many times its value
 * @param wantFactor the same for a want
 * @param ownMakeFactor an item the resident's role makes is given at this share of its value
 * @param askAtLowestShrewdness a resident's ask, as a share of what it gives, at {@code SHREWDNESS} 0
 * @param askShrewdnessSpan how much that share grows from {@code SHREWDNESS} 0 to 1
 * @param neighbourAskAtLowestGenerosity a seller's ask of a neighbour, as a share of its ask, at {@code GENEROSITY} 0
 * @param neighbourAskGenerositySpan how much that share falls from {@code GENEROSITY} 0 to 1
 * @param neighbourGapShareWhenBothMeek the seller's share of the haggling gap when neither resident is shrewd at all
 * @param neighbourMaxPayment the most of one payment item a neighbour deal may ask
 * @param starvingFoodFactor food a hungry resident receives counts this many times its value, in place of the need or
 *     want factor ({@code villagers.starving-food-percent} ÷ 100, Core API 3.9, 1 to 10; "A starving
 *     villager should value food over emeralds or other items in a trade or deal")
 */
public record VillagerTradeTerms(
    double needFactor,
    double wantFactor,
    double ownMakeFactor,
    double askAtLowestShrewdness,
    double askShrewdnessSpan,
    double neighbourAskAtLowestGenerosity,
    double neighbourAskGenerositySpan,
    double neighbourGapShareWhenBothMeek,
    int neighbourMaxPayment,
    double starvingFoodFactor
) {
    /** The factor keys, after {@code economy.factors.}, in the order of the components. */
    static final String[] KEYS = {
        "villagers.need-factor", "villagers.want-factor", "villagers.own-make-factor", "villagers.ask-at-lowest-shrewdness",
        "villagers.ask-shrewdness-span", "villagers.neighbour-ask-at-lowest-generosity", "villagers.neighbour-ask-generosity-span",
        "villagers.neighbour-gap-share-when-both-meek", "villagers.neighbour-max-payment", "villagers.starving-food-percent"
    };

    /** Refuses values no Core configuration accepts, so a broken snapshot never prices a trade. */
    public VillagerTradeTerms {
        if (!(needFactor >= 1.0D) || !(wantFactor >= 1.0D) || !(ownMakeFactor > 0.0D) || ownMakeFactor > 1.0D
            || !(askAtLowestShrewdness > 0.0D) || !(askShrewdnessSpan >= 0.0D) || !(neighbourAskGenerositySpan >= 0.0D)
            || !(neighbourAskAtLowestGenerosity - neighbourAskGenerositySpan >= 0.1D - 1.0E-9D)
            || !(neighbourGapShareWhenBothMeek >= 0.0D) || neighbourGapShareWhenBothMeek > 1.0D || neighbourMaxPayment < 1
            || !(starvingFoodFactor >= 1.0D) || starvingFoodFactor > 10.0D
            || !Double.isFinite(needFactor + wantFactor + askAtLowestShrewdness + askShrewdnessSpan + neighbourAskAtLowestGenerosity)) {
            throw new IllegalArgumentException("trade terms out of range");
        }
    }

    /**
     * Reads the terms from one snapshot.
     *
     * @param snapshot Core's economy
     * @return the terms, empty when any factor is missing or out of range
     */
    public static Optional<VillagerTradeTerms> read(final EconomySnapshot snapshot) {
        final double[] read = new double[KEYS.length];
        for (int index = 0; index < KEYS.length; index++) {
            final OptionalDouble factor = snapshot.factor(KEYS[index]);
            if (factor.isEmpty()) {
                return Optional.empty();
            }
            read[index] = factor.getAsDouble();
        }
        try {
            return Optional.of(new VillagerTradeTerms(read[0], read[1], read[2], read[3], read[4], read[5], read[6], read[7],
                (int) Math.round(read[8]), read[9] / 100.0D));
        } catch (IllegalArgumentException failure) {
            return Optional.empty();
        }
    }

    /**
     * The ask's share of what the resident gives.
     *
     * @param shrewdness its {@link VillagerDisposition#SHREWDNESS}, clamped to 0..1, neutral when not finite
     * @return {@link #askAtLowestShrewdness} plus {@link #askShrewdnessSpan} times it
     */
    public double askFactor(final double shrewdness) {
        return this.askAtLowestShrewdness + this.askShrewdnessSpan * unit(shrewdness);
    }

    /**
     * A seller's ask of a neighbour, as a share of its ask.
     *
     * @param generosity its {@link VillagerDisposition#GENEROSITY}, clamped to 0..1, neutral when not finite
     * @return {@link #neighbourAskAtLowestGenerosity} less {@link #neighbourAskGenerositySpan} times it
     */
    public double neighbourAskShare(final double generosity) {
        return this.neighbourAskAtLowestGenerosity - this.neighbourAskGenerositySpan * unit(generosity);
    }

    /**
     * @param value a disposition
     * @return it clamped to 0..1, neutral when not finite
     */
    public static double unit(final double value) {
        return Double.isFinite(value) ? Math.max(0.0D, Math.min(1.0D, value)) : VillagerDisposition.NEUTRAL;
    }
}
