package ai.epic.villagers.api;

/**
 * A stable trait of one character that Villagers applies in its own behavior (since Villagers API
 * 2.5), set by a consumer such as EpicAI-Minds from the character's persona through
 * {@link VillagerDispositionService}. Each value runs from 0.0 to 1.0; {@link #NEUTRAL} (0.5), or no
 * value, is Villagers' behavior without dispositions. Villagers reads the values inside its own
 * passes; no consumer is asked per decision.
 */
public enum VillagerDisposition {
    /**
     * How readily the character shares. Below neutral it hands a needy neighbour proportionally less
     * of what it can spare (nothing at 0.0) and keeps more food back from a player's give request
     * (16 at 0.0 instead of 4). Above neutral it hands a needy neighbour food down to the 4 it needs
     * itself at 1.0, instead of keeping 16. Work kit its role needs is never shared either way.
     */
    GENEROSITY,
    /**
     * How readily the character stops for a player. The greeting a right-click starts lasts the
     * operator's {@code greetings.hold-ticks} times twice this value (no greeting at 0.0, twice as
     * long at 1.0, at most 600 ticks).
     */
    SOCIABILITY,
    /**
     * How hard the character bargains (since Villagers API 2.11). Its ask for what it gives in a
     * trade is the value of those items times {@code 0.75 + 0.5 × SHREWDNESS} at EpicAI-Core's shipped
     * factors ({@code economy.factors.villagers.ask-*}, since 2.20 Core's settings): a quarter under
     * value at 0.0, at value at neutral, a quarter over at 1.0 ({@link VillagerTradeQuote}).
     * {@link #GENEROSITY} does not enter the price.
     */
    SHREWDNESS,
    /**
     * How readily optional leisure gives way to being available for work (since API 3.18).
     * The existing outing/roam admission chance is multiplied by twice one minus this value,
     * capped at one. Neutral preserves the old chance, 1.0 starts no optional outing, and 0.0
     * permits up to twice the usual chance. It changes no duty, food work, sleep or safety rule.
     */
    DILIGENCE,
    /**
     * Readiness to join village defence (since API 3.18): among free on-duty guards within the
     * existing response radius, higher courage volunteers first, then the nearest at equal courage.
     * Engaged guards keep their targets; no civilian is made a guard, and native retreat/escape
     * thresholds, last-guard, consent and other refusals are unchanged.
     */
    COURAGE,
    /**
     * How freely a character initially stops for an unfamiliar player (since API 3.19).
     * Only complete actual-met recognition from both the consumer and Villagers' own direct-contact
     * boundary can establish unfamiliarity: the sociability-scaled
     * greeting duration is then multiplied by twice this value, capped at the existing maximum.
     * Known players and unknown/incomplete recognition keep the usual greeting. Neutral preserves
     * behavior; no request, ongoing conversation, price, consent or safety rule changes.
     */
    TRUST;

    /** The value that means Villagers' behavior without dispositions. */
    public static final double NEUTRAL = 0.5D;
}
