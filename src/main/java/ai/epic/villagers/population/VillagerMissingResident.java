package ai.epic.villagers.population;

import ai.epic.core.api.WorldPosition;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One resident an unpark could not bring back yet, as {@link VillagerResidentParking#missing} reads it: who, why, and when
 * and where the next try comes. {@code /epicaivillagers park status} and {@code status} and the AI tools show it. Immutable.
 *
 * @param resident the resident as the roster has it, whose bed is kept for it
 * @param failures how many tries failed
 * @param refusal the code of what refused the last try at the last place it asked for, Core's own or one of
 *     {@link VillagerParkedReturns}
 * @param since when it was first missed
 * @param secondsToNextTry seconds until the next try may come, 0 when it is due; tries come only while the villages are
 *     awake, so later when they rest
 * @param trying whether Core is making its body now
 * @param place where it stood when it was parked and is asked for first, empty when no place was kept
 * @param atItsBed whether the next try, or the one under way, asks for it at its bed when there is no room at that place:
 *     from try {@link #BED_FROM_TRY} on, and always without a kept place
 * @param goodsKept whether what it carried is still kept for it
 */
public record VillagerMissingResident(
    VillagerResident resident,
    int failures,
    String refusal,
    Instant since,
    long secondsToNextTry,
    boolean trying,
    Optional<WorldPosition> place,
    boolean atItsBed,
    boolean goodsKept
) {
    /** The longest pause between two tries, in minutes. */
    public static final long LONGEST_PAUSE_MINUTES = VillagerParkingStore.LONGEST_PAUSE_MILLIS / 60_000L;
    /** The first try that asks for a resident at its bed as well, about an hour after the first failure with a player online. */
    public static final int BED_FROM_TRY = VillagerParkedReturns.BED_FROM_TRY;

    /** Requires every part, and somewhere to return to. */
    public VillagerMissingResident {
        Objects.requireNonNull(resident, "resident");
        Objects.requireNonNull(refusal, "refusal");
        Objects.requireNonNull(since, "since");
        Objects.requireNonNull(place, "place");
        if (place.isEmpty() && !atItsBed) {
            throw new IllegalArgumentException("Without a kept place a resident returns to its bed.");
        }
    }
}
