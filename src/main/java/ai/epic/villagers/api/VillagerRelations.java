package ai.epic.villagers.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Whom a character counts as friends and what it likes to do with its free time (since Villagers API 3.3), as a
 * consumer set them through {@link VillagerRelationsService}, and since 3.8 whom it likes and dislikes
 * ({@link VillagerStanding}). Construct it with {@link #of}, never the canonical constructor: a later minor version may
 * add a component and keep {@link #of} as it is.
 *
 * @param friends other characters' identities, at most {@link VillagerRelationsService#MAX_FRIENDS}, none twice
 * @param pastimes what it likes to do, at most {@link VillagerRelationsService#MAX_PASTIMES}, none twice
 * @param standing whom it likes and dislikes (since 3.8), {@link VillagerStanding#NONE} for nobody
 * @param metPlayers complete actual-met player UUID set for the consumer's publication boundary in this incarnation (since 3.19), at most
 *     {@link VillagerRelationsService#MAX_MET_PLAYERS}; empty Optional means UNKNOWN/incomplete,
 *     never no acquaintances. A present empty set certifies complete coverage with no meetings.
 *     Names, opinions and partial legacy memories cannot establish this completeness. Villagers
 *     joins its own direct-contact knowledge/coverage before treating any absent UUID as unfamiliar.
 */
public record VillagerRelations(List<UUID> friends, List<VillagerPastime> pastimes, VillagerStanding standing,
    Optional<Set<UUID>> metPlayers) {
    /** No friends, no pastimes, nobody liked or disliked: a character behaves as it would with nothing set. */
    public static final VillagerRelations NONE = new VillagerRelations(List.of(), List.of(), VillagerStanding.NONE, Optional.empty());

    /** Copies both lists and checks their bounds. */
    public VillagerRelations {
        friends = List.copyOf(Objects.requireNonNull(friends, "friends"));
        pastimes = List.copyOf(Objects.requireNonNull(pastimes, "pastimes"));
        Objects.requireNonNull(standing, "standing");
        metPlayers=Objects.requireNonNull(metPlayers,"metPlayers").map(Set::copyOf);
        if(metPlayers.filter(players->players.size()>VillagerRelationsService.MAX_MET_PLAYERS).isPresent()) {
            throw new IllegalArgumentException("Complete met-player sets cannot be truncated; use UNKNOWN above the bound.");
        }
        if (friends.size() > VillagerRelationsService.MAX_FRIENDS || new HashSet<>(friends).size() != friends.size()) {
            throw new IllegalArgumentException("At most " + VillagerRelationsService.MAX_FRIENDS + " friends, none twice.");
        }
        if (pastimes.size() > VillagerRelationsService.MAX_PASTIMES || new HashSet<>(pastimes).size() != pastimes.size()) {
            throw new IllegalArgumentException("At most " + VillagerRelationsService.MAX_PASTIMES + " pastimes, none twice.");
        }
    }

    /**
     * @param friends other characters' identities
     * @param pastimes what it likes to do
     * @return the relations
     * @throws IllegalArgumentException for more than the bounds allow or a repeat
     */
    public static VillagerRelations of(final List<UUID> friends, final List<VillagerPastime> pastimes) {
        return new VillagerRelations(friends, pastimes, VillagerStanding.NONE, Optional.empty());
    }

    /**
     * @param friends other characters' identities
     * @param pastimes what it likes to do
     * @param standing whom it likes and dislikes (since 3.8)
     * @return the relations
     * @throws IllegalArgumentException for more than the bounds allow or a repeat
     */
    public static VillagerRelations of(final List<UUID> friends, final List<VillagerPastime> pastimes, final VillagerStanding standing) {
        return new VillagerRelations(friends, pastimes, standing, Optional.empty());
    }

    /**
     * Adds complete actual-met knowledge to this whole relation replacement.
     *
     * @param players complete current-incarnation consumer-published contacts, or UNKNOWN when completeness cannot be certified
     * @return immutable relations with that recognition evidence
     */
    public VillagerRelations withMetPlayers(final Optional<Set<UUID>> players) {
        return new VillagerRelations(this.friends,this.pastimes,this.standing,players);
    }

    /** @return whether nothing is set */
    public boolean empty() {
        return this.friends.isEmpty() && this.pastimes.isEmpty() && this.standing.empty() && this.metPlayers.isEmpty();
    }
}
