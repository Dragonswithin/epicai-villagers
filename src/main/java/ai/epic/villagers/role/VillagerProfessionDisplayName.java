package ai.epic.villagers.role;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/** Converts stable profession identifiers into concise title-cased player-facing labels. */
public final class VillagerProfessionDisplayName {
    private VillagerProfessionDisplayName() {
    }

    /**
     * Title-cases an identifier such as {@code stone_mason} to {@code Stone Mason}.
     *
     * @param professionId non-blank profession identifier
     * @return display label without any {@code Village} prefix
     */
    public static String displayName(final String professionId) {
        if (professionId == null || professionId.isBlank()) {
            throw new IllegalArgumentException("Profession ID must not be blank.");
        }
        return Arrays.stream(professionId.trim().toLowerCase(Locale.ROOT).split("_+"))
            .filter(part -> !part.isBlank())
            .map(part -> Character.toUpperCase(part.charAt(0)) + part.substring(1))
            .collect(Collectors.joining(" "));
    }
}
