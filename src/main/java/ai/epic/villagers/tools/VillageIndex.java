package ai.epic.villagers.tools;

import ai.epic.villagers.api.VillagerResidentProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The villages that recorded residents live in, taken once for an answer, and how a call names one: by its ID, which is
 * the village key the commands print, or by the name a consumer gave it. A village is grouped from its residents' profiles
 * ({@link ai.epic.villagers.service.VillagerResidentProfiles}), as the public services do it. Server-thread only.
 *
 * @param villages the villages in ID order
 */
record VillageIndex(List<Village> villages) {
    /** Where a caller finds the villages there are. */
    private static final String LISTED = " The villages operation lists them.";

    /**
     * One village.
     *
     * @param id its key
     * @param name the name a consumer gave it, empty for one without
     * @param residents its recorded residents in bed order, a dead one until its replacement lives
     */
    record Village(String id, Optional<String> name, List<VillagerResidentProfile> residents) {
    }

    /**
     * @param owners the owners to read
     * @return the villages now
     */
    static VillageIndex of(final VillageToolOwners owners) {
        final Map<String, List<VillagerResidentProfile>> byKey = new TreeMap<>();
        owners.profiles().all().forEach(profile -> byKey.computeIfAbsent(profile.villageKey(), key -> new ArrayList<>()).add(profile));
        return new VillageIndex(byKey.entrySet().stream()
            .map(entry -> new Village(entry.getKey(), owners.villageNames().apply(entry.getKey()), List.copyOf(entry.getValue()))).toList());
    }

    /**
     * Finds the village a call names.
     *
     * @param given its ID or its name, in any case
     * @param owners the owners, to tell a forgotten village from one there never was
     * @return the village
     * @throws ToolFailure when there is none, or several of that name
     */
    Village find(final String given, final VillageToolOwners owners) throws ToolFailure {
        final Optional<Village> byId = this.villages.stream().filter(village -> village.id().equals(given)).findFirst();
        if (byId.isPresent()) {
            return byId.orElseThrow();
        }
        final List<Village> named = this.villages.stream()
            .filter(village -> village.name().filter(given::equalsIgnoreCase).isPresent()).toList();
        if (named.size() > 1) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, named.size() + " villages are called " + given + ". Give one ID: "
                + named.stream().map(Village::id).collect(Collectors.joining(", ")));
        }
        if (named.size() == 1) {
            return named.getFirst();
        }
        final Integer barred = owners.forgotten().barredBeds().get(given);
        throw new ToolFailure(ToolFailure.Code.NOT_FOUND, barred != null
            ? "That village was forgotten by an operator: nobody lives in it and " + barred + " of its beds take nobody."
            : "No village of recorded residents has that ID or name." + LISTED);
    }
}
