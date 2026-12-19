package ai.epic.villagers.service;

import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEncounterService;
import ai.epic.villagers.api.VillagerEngagementService;
import ai.epic.villagers.api.VillagerEventService;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerSpeechService;
import ai.epic.villagers.api.VillagersApiVersion;
import java.util.Objects;

/**
 * Immutable root of the public Villagers API as registered with Paper's ServicesManager; it
 * only groups the composed services and reports {@link VillagersApiVersion#CURRENT}.
 *
 * @param residents resident lookups
 * @param engagements conversation holds
 * @param events lifecycle events
 * @param requests resident requests (since 2.3)
 * @param dispositions characters' stored dispositions (since 2.5)
 * @param encounters encounters between residents (since 2.9)
 * @param speech consumers' lines over residents (since 2.10)
 * @param warnings optional literal warning presentation (since5.2)
 * @param villages village names and descriptions (since 2.14)
 * @param relations characters' friends and pastimes (since 3.3)
 * @param foundProperty protected returns to the player who dropped the item (since 6.6)
 */
public record DefaultEpicAiVillagersApi(
    VillagerResidentService residents,
    VillagerEngagementService engagements,
    VillagerEventService events,
    VillagerRequestService requests,
    VillagerDispositionService dispositions,
    VillagerEncounterService encounters,
    VillagerSpeechService speech,
    ai.epic.villagers.api.VillagerWarningService warnings,
    ai.epic.villagers.api.VillagerVillageService villages,
    ai.epic.villagers.api.VillagerRelationsService relations,
    ai.epic.villagers.api.VillagerFoundPropertyService foundProperty
) implements EpicAiVillagersApi {
    /** Validates every service. */
    public DefaultEpicAiVillagersApi {
        Objects.requireNonNull(residents, "residents");
        Objects.requireNonNull(engagements, "engagements");
        Objects.requireNonNull(events, "events");
        Objects.requireNonNull(requests, "requests");
        Objects.requireNonNull(dispositions, "dispositions");
        Objects.requireNonNull(encounters, "encounters");
        Objects.requireNonNull(speech, "speech");
        Objects.requireNonNull(warnings, "warnings");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(relations, "relations");
        Objects.requireNonNull(foundProperty, "foundProperty");
    }

    @Override
    public VillagersApiVersion apiVersion() {
        return VillagersApiVersion.CURRENT;
    }
}
