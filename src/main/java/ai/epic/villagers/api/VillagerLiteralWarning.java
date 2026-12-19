package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * An existing Villagers policy warning to its one exact offending player (since5.2).
 * This is literal owner speech, not a model prompt or a new event/memory fact.
 *
 * @param speaker current roster character, never an inferred occupant/name
 * @param listenerId exact existing offender UUID; not a recipient search or talk-permission gate
 * @param text literal warning whose words the presenter must preserve
 */
public record VillagerLiteralWarning(VillagerResidentProfile speaker, UUID listenerId, String text) {
    /** Requires complete identity, recipient and literal words. */
    public VillagerLiteralWarning {
        Objects.requireNonNull(speaker, "speaker");
        Objects.requireNonNull(listenerId, "listenerId");
        Objects.requireNonNull(text, "text");
        if (text.isBlank()) { throw new IllegalArgumentException("A literal warning needs its words."); }
    }
}
