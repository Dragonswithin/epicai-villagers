package ai.epic.villagers.api;

import java.util.Objects;

/**
 * The end notice on a conversation hold that Villagers is ending for a neighbour's need (since Villagers API 3.13; the maintainer,
 * 2026-11-15: a resident leaves a player's talk only for a starving neighbour, and says so). It appears on
 * {@link VillagerEngagementStatus#leaving()} while the hold still stands, for {@code endsAtTick - atTick} ticks in which
 * the holder may have the resident say why, and stays on the hold's status once it has ended {@code RELEASED}. The hold
 * ends at {@code endsAtTick} whatever the holder does; the holder may release it sooner.
 *
 * @param reasonCode why the resident goes: {@value #FEEDS_NEIGHBOUR}
 * @param forName the name of the resident it goes to, as that resident is called; never a player's name
 * @param atTick server tick the notice was given
 * @param endsAtTick server tick at which the hold ends
 */
public record VillagerEngagementLeaving(String reasonCode, String forName, long atTick, long endsAtTick) {
    /** The resident goes to feed a neighbour at the edge of starving. */
    public static final String FEEDS_NEIGHBOUR = "feeds_neighbour";

    /** Validates the components. */
    public VillagerEngagementLeaving {
        Objects.requireNonNull(reasonCode, "reasonCode");
        Objects.requireNonNull(forName, "forName");
        if (endsAtTick < atTick) {
            throw new IllegalArgumentException("A notice cannot end before it is given.");
        }
    }

    /** @return the grace in ticks between the notice and the hold's end */
    public long graceTicks() {
        return this.endsAtTick - this.atTick;
    }
}
