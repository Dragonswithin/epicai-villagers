package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerStanding;
import ai.epic.villagers.economy.VillagerTradeValues;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * Whom each character likes and dislikes (Villagers API 3.8, {@link VillagerStanding}; Minds' item 24, "relationships
 * that change behaviour", ordered by Minds as director on 2026-11-15), read for the owners that act on it: the gifts and
 * deals between neighbours, encounters and leisure visits, the requests of players, and prices. Reads the relations a
 * consumer stored each time it is asked, so it keeps no state of its own; with nothing set every answer is neutral and
 * behaviour is as before. Server-thread only.
 *
 * <p>The price ({@link #askPercent}): the ask toward a liked or disliked counterpart is scaled by Core's
 * {@link #LIKED_KEY} or {@link #DISLIKED_KEY} as a percent; a Core without them scales nothing (
 * "Everything in Core": a factor that scales a price is Core's, and its default of 100 changes nothing).</p>
 */
final class VillagerStandings {
    /** Core factor: the ask toward a liked counterpart, as a percent of the ordinary ask. */
    static final String LIKED_KEY = "villagers.standing-liked-percent";
    /** Core factor: the ask toward a disliked counterpart, as a percent of the ordinary ask. */
    static final String DISLIKED_KEY = "villagers.standing-disliked-percent";

    /** How one stands toward a counterpart. */
    enum Toward {
        /** Neither liked nor disliked. */
        NEUTRAL,
        /** Liked. */
        LIKED,
        /** Disliked. */
        DISLIKED
    }

    /** Nobody likes or dislikes anybody. */
    static final VillagerStandings NONE = new VillagerStandings(identity -> VillagerRelations.NONE);

    private final Function<UUID, VillagerRelations> relations;

    /** @param relations each character's relations a consumer stored, {@link VillagerRelations#NONE} for none */
    VillagerStandings(final Function<UUID, VillagerRelations> relations) {
        this.relations = Objects.requireNonNull(relations, "relations");
    }

    /**
     * @param identity a character
     * @param other another character
     * @return how the first stands toward the second; a friend counts as liked
     */
    Toward towardResident(final UUID identity, final UUID other) {
        final VillagerRelations of = this.relations.apply(identity);
        if (of.standing().dislikedResidents().contains(other)) {
            return Toward.DISLIKED;
        }
        return of.standing().likedResidents().contains(other) || of.friends().contains(other) ? Toward.LIKED : Toward.NEUTRAL;
    }

    /**
     * @param identity a character
     * @param player a player's Minecraft UUID
     * @return how the character stands toward the player
     */
    Toward towardPlayer(final UUID identity, final UUID player) {
        final VillagerStanding standing = this.relations.apply(identity).standing();
        return standing.dislikedPlayers().contains(player) ? Toward.DISLIKED
            : standing.likedPlayers().contains(player) ? Toward.LIKED : Toward.NEUTRAL;
    }

    /** @return whether either of two characters dislikes the other: they are never paired or sent to each other */
    boolean averse(final UUID first, final UUID second) {
        return this.towardResident(first, second) == Toward.DISLIKED || this.towardResident(second, first) == Toward.DISLIKED;
    }

    /** @return whether either of two characters likes the other, a friend counting as liked */
    boolean fond(final UUID first, final UUID second) {
        return this.towardResident(first, second) == Toward.LIKED || this.towardResident(second, first) == Toward.LIKED;
    }

    /**
     * The ask toward a counterpart, as a share of the ordinary ask.
     *
     * @param v this decision's valuation
     * @param toward how the asker stands toward its counterpart
     * @return Core's percent for liked or disliked, over 100; 1 for neutral or while Core has no such factor
     */
    static double askShare(final VillagerTradeValues.Valuation v, final Toward toward) {
        if (toward == Toward.NEUTRAL) {
            return 1.0D;
        }
        final java.util.OptionalDouble percent = v.snapshot().factor(toward == Toward.LIKED ? LIKED_KEY : DISLIKED_KEY);
        return percent.isPresent() && percent.getAsDouble() > 0.0D ? percent.getAsDouble() / 100.0D : 1.0D;
    }
}
