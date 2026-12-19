package ai.epic.villagers.api;

import java.util.Objects;

/**
 * One place a resident can be sent to now, with a plain English label a consumer may show a
 * language model, such as {@code "the village bell"} or {@code "Ada the farmer"} (since Villagers
 * API 2.3).
 *
 * @param place the place to pass back in a {@link VillagerRequestAction.GoTo}
 * @param label short plain label, 1..64 characters
 */
public record VillagerPlaceOption(VillagerRequestPlace place, String label) {
    /** Validates both components. */
    public VillagerPlaceOption {
        Objects.requireNonNull(place, "place");
        if (label == null || label.isBlank() || label.length() > 64) {
            throw new IllegalArgumentException("A place label must be 1-64 characters.");
        }
    }
}
