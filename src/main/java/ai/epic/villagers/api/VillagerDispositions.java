package ai.epic.villagers.api;

import ai.epic.core.api.PluginKey;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One character's dispositions (since Villagers API 2.5): the values set for it, each within 0.0 to
 * 1.0. A disposition with no value reads {@link VillagerDisposition#NEUTRAL}.
 *
 * @param identityId the character
 * @param values the values set, by disposition
 * @param setBy the plugin that set them, empty when none were set
 */
public record VillagerDispositions(UUID identityId, Map<VillagerDisposition, Double> values, Optional<PluginKey> setBy) {
    /** Copies the values and checks every one is within 0.0 to 1.0. */
    public VillagerDispositions {
        Objects.requireNonNull(identityId, "identityId");
        final Map<VillagerDisposition, Double> copy = new EnumMap<>(VillagerDisposition.class);
        Objects.requireNonNull(values, "values").forEach((kind, value) -> {
            Objects.requireNonNull(kind, "disposition");
            if (value == null || !(value >= 0.0D && value <= 1.0D)) {
                throw new IllegalArgumentException(kind + " must be within 0.0 and 1.0.");
            }
            copy.put(kind, value);
        });
        values = Map.copyOf(copy);
        setBy = setBy == null ? Optional.empty() : setBy;
    }

    /**
     * A character with no dispositions set.
     *
     * @param identityId the character
     * @return neutral dispositions
     */
    public static VillagerDispositions neutral(final UUID identityId) {
        return new VillagerDispositions(identityId, Map.of(), Optional.empty());
    }

    /**
     * Reads one disposition.
     *
     * @param disposition the disposition
     * @return its value, or {@link VillagerDisposition#NEUTRAL} when none was set
     */
    public double value(final VillagerDisposition disposition) {
        return this.values.getOrDefault(disposition, VillagerDisposition.NEUTRAL);
    }
}
