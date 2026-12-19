package ai.epic.villagers.population;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Objects;
import java.util.UUID;

/**
 * One temporary Core read lease for the known bed of a durable replacement. A repeat polls the
 * same request and exact 16-block hostile survey footprint. Core owns chunk availability, expiry
 * and tickets. The population coordinator releases this transient server-thread lease when the
 * attempt ends, parking starts or the plugin stops. A lease supplies no safety or spawn decision.
 */
interface VillagerReplacementFootprint {
    enum State { WAITING, READY, UNAVAILABLE }

    State poll();
    void close();

    /** Opens an owner-bound handle without reading the world or requesting a second footprint. */
    static VillagerReplacementFootprint at(final WorldSurveyService survey, final WorldPosition center) {
        Objects.requireNonNull(center);
        final UUID request = UUID.randomUUID();
        final int radius = (int) ai.epic.villagers.runtime.VillagerDeathPlaces.HOLD_BLOCKS;
        return new VillagerReplacementFootprint() {
            @Override public State poll() {
                final var result = survey.retainExistingArea(VillagerOwnership.PLUGIN_KEY, request, center, radius);
                if (!result.succeeded()) {
                    return State.UNAVAILABLE;
                }
                return result.value().orElse(false) ? State.READY : State.WAITING;
            }
            @Override public void close() {
                survey.releaseExistingArea(VillagerOwnership.PLUGIN_KEY, request, center, radius);
            }
        };
    }
}
