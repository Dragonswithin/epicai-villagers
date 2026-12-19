package ai.epic.villagers.runtime;

import java.util.Objects;

/**
 * The parts of the {@link VillagerRuntimeHost} that the public Villagers services read, handed out
 * together by {@link VillagerRuntimeHost#views()} because the services are registered before the
 * host exists and resolve it on each call.
 *
 * @param activity each resident's present activity ({@code VillagerResidentService.activity})
 * @param policyActivity completed-pass recorded owner intentions
 * @param wishlists each resident's wishes ({@code VillagerResidentService.wishlist})
 * @param requests the resident request desk ({@code VillagerRequestService})
 * @param villages village snapshots ({@code VillagerResidentService.village})
 * @param holds what conversation holds stop, and which residents a raid duty keeps from one
 *     ({@code VillagerEngagementService.engage})
 * @param encounters encounters between residents and the deals of their trades
 *     ({@code VillagerEncounterService}, API 2.9 and 2.13)
 * @param speech residents' lines, which consumers relay through {@code VillagerSpeechService} (API 2.10)
 * @param descriptions village descriptions ({@code VillagerVillageService.description}, API 2.14)
 */
public record VillagerPublicViews(
    VillagerActivityReporter activity,
    VillagerPolicyActivities policyActivity,
    VillagerWishlists wishlists,
    VillagerResidentRequests requests,
    VillagerVillageSnapshots villages,
    VillagerHoldPreemption holds,
    VillagerResidentEncounters encounters,
    VillagerSpeech speech,
    VillagerVillageDescriptions descriptions,
    VillagerHomeStorageObservations homeStorage
) {
    /** Validates every part. */
    public VillagerPublicViews {
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(policyActivity, "policyActivity");
        Objects.requireNonNull(wishlists, "wishlists");
        Objects.requireNonNull(requests, "requests");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(holds, "holds");
        Objects.requireNonNull(encounters, "encounters");
        Objects.requireNonNull(speech, "speech");
        Objects.requireNonNull(descriptions, "descriptions");
        Objects.requireNonNull(homeStorage, "homeStorage");
    }
}
