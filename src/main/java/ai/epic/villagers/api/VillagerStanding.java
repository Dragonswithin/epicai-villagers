package ai.epic.villagers.api;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Whom a character likes and dislikes (since Villagers API 3.8), part of its {@link VillagerRelations}: other characters
 * by identity and players by their Minecraft UUID, at most {@link #MAX_EACH} in each set, none liked and disliked at once.
 * Villagers alone decides what it changes, inside every rule that stands: no gift or favour to a disliked player; a
 * neighbour's gift or deal passes over a disliked resident while another can serve; encounters and leisure visits prefer
 * the liked and never choose the disliked; and the ask toward a liked or disliked counterpart is scaled by Core's
 * {@code economy.factors.villagers.standing-liked-percent} and {@code standing-disliked-percent}.
 *
 * @param likedResidents characters it likes
 * @param dislikedResidents characters it dislikes
 * @param likedPlayers players it likes
 * @param dislikedPlayers players it dislikes
 */
public record VillagerStanding(Set<UUID> likedResidents, Set<UUID> dislikedResidents, Set<UUID> likedPlayers, Set<UUID> dislikedPlayers) {
    /** Most entries in each set. */
    public static final int MAX_EACH = 8;

    /** Nobody liked or disliked. */
    public static final VillagerStanding NONE = new VillagerStanding(Set.of(), Set.of(), Set.of(), Set.of());

    /** Copies the sets and checks their bounds. */
    public VillagerStanding {
        likedResidents = Set.copyOf(Objects.requireNonNull(likedResidents, "likedResidents"));
        dislikedResidents = Set.copyOf(Objects.requireNonNull(dislikedResidents, "dislikedResidents"));
        likedPlayers = Set.copyOf(Objects.requireNonNull(likedPlayers, "likedPlayers"));
        dislikedPlayers = Set.copyOf(Objects.requireNonNull(dislikedPlayers, "dislikedPlayers"));
        for (Set<UUID> each : java.util.List.of(likedResidents, dislikedResidents, likedPlayers, dislikedPlayers)) {
            if (each.size() > MAX_EACH) {
                throw new IllegalArgumentException("At most " + MAX_EACH + " in each set of standing.");
            }
        }
        if (overlap(likedResidents, dislikedResidents) || overlap(likedPlayers, dislikedPlayers)) {
            throw new IllegalArgumentException("Nobody is liked and disliked at once.");
        }
    }

    /** @return whether nobody is liked or disliked */
    public boolean empty() {
        return this.likedResidents.isEmpty() && this.dislikedResidents.isEmpty() && this.likedPlayers.isEmpty() && this.dislikedPlayers.isEmpty();
    }

    private static boolean overlap(final Set<UUID> first, final Set<UUID> second) {
        final Set<UUID> both = new HashSet<>(first);
        both.retainAll(second);
        return !both.isEmpty();
    }
}
