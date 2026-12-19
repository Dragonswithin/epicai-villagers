package ai.epic.villagers.role;

import java.util.regex.Pattern;

/**
 * Stable lowercase role identifier owned by EpicAI Villagers.
 *
 * @param value 1..48 characters of {@code [a-z0-9]} followed by {@code [a-z0-9._-]}
 */
public record VillagerRoleKey(String value) {
    private static final int MAX_LENGTH = 48;
    private static final Pattern SAFE_VALUE = Pattern.compile("[a-z0-9][a-z0-9._-]*");

    /** Validates the bounded lowercase identifier. */
    public VillagerRoleKey {
        if (value == null
            || value.length() > MAX_LENGTH
            || !SAFE_VALUE.matcher(value).matches()) {
            throw new IllegalArgumentException(
                "Villager role key must be 1-48 lowercase safe characters"
            );
        }
    }
}
