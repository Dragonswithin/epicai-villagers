package ai.epic.villagers.tools;

import ai.epic.core.api.ApiVersion;
import ai.epic.villagers.core.VillagerCoreContract;
import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.runtime.VillagerPassStatus;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Answers the {@code status} operation of the AI tools: which versions run together, whether the database answers, whether
 * the behaviours run and why not, how many villages and residents there are, and who is missing since an unpark. The counts
 * are those of {@code /epicaivillagers status} and of the {@code runtime:} lines of {@code /epicaivillagers plan}.
 * Server-thread only.
 */
final class StatusAnswer {
    /** Missing residents named in one answer; {@code counts} has them all, and the residents operation marks each. */
    private static final int MAX_MISSING = 25;

    private StatusAnswer() {
    }

    /**
     * @param owners the owners to read
     * @return the state of the plugin now
     */
    static Map<String, Object> of(final VillageToolOwners owners) {
        final RuntimeState state = RuntimeState.of(owners);
        final Optional<VillagerRuntimeReads> runtime = owners.runtime().get();
        return ToolJson.object("version", owners.pluginVersion(), "state", state.word(), "why", state.why(),
            "coreApi", ToolJson.object("found", text(owners.coreApi()), "required", text(VillagerCoreContract.REQUIRED_API)),
            "database", database(owners.database()), "counts", counts(owners, runtime),
            "missingSinceUnpark", missing(owners),
            "runtime", runtime.map(reads -> passes(reads.passes())).orElse(null),
            "forgottenVillages", forgotten(owners));
    }

    private static String text(final ApiVersion version) {
        return version.major() + "." + version.minor();
    }

    private static Map<String, Object> database(final VillagerDatabase database) {
        try {
            return ToolJson.object("file", VillagerDatabase.FILE_NAME, "readable", true, "schemaVersion", database.schemaVersion());
        } catch (final IOException failure) {
            return ToolJson.object("file", VillagerDatabase.FILE_NAME, "readable", false, "why", failure.getMessage());
        }
    }

    private static Map<String, Object> counts(final VillageToolOwners owners, final Optional<VillagerRuntimeReads> runtime) {
        final VillagerPopulationStatus population = owners.population();
        final Map<String, Object> counts = ToolJson.object("villages", VillageIndex.of(owners).villages().size(),
            "residents", population.residents(), "pendingReplacements", population.pending().size(),
            "missingSinceUnpark", population.missing().size());
        runtime.ifPresent(reads -> {
            final Map<String, VillagerRuntimeReads.Sight> sights = reads.villages();
            counts.put("observedVillages", sights.size());
            counts.put("alarmedVillages", (int) sights.values().stream().filter(sight -> sight.alarm().isPresent()).count());
            counts.put("observedResidents", reads.passes().residents());
            counts.put("onTheRoadToAnotherVillage",
                (int) owners.roster().all().stream().filter(resident -> reads.relocating(resident.identityId())).count());
        });
        return counts;
    }

    private static List<Map<String, Object>> missing(final VillageToolOwners owners) {
        return owners.population().missing().stream().limit(MAX_MISSING).map(missing -> {
            final Map<String, Object> row = ToolJson.object("id", missing.resident().identityId().toString(),
                "name", missing.resident().identityName(), "role", missing.resident().owner().professionId());
            row.putAll(Answers.missing(missing, owners.worlds()));
            return row;
        }).toList();
    }

    private static Map<String, Object> passes(final VillagerPassStatus passes) {
        return ToolJson.object("lastPassBeganTicksAgo", Answers.orNull(passes.beganTicksAgo()),
            "lastRanThroughTicksAgo", Answers.orNull(passes.completedTicksAgo()),
            "lastRestedOrParkedTicksAgo", Answers.orNull(passes.idleTicksAgo()), "passesFailedSinceStart", passes.failed(),
            "allActorsRead", passes.complete(), "residentsByPhase", passes.phases(), "guardsOnDuty", passes.onDuty(),
            "working", passes.working(), "patrolling", passes.patrolling(), "strolling", passes.strolling(),
            "goingHomeOrToBed", passes.goingHome(), "residentsByTaskAtLastFullPass", passes.driven(), "activityLog", passes.activityLog());
    }

    private static List<Map<String, Object>> forgotten(final VillageToolOwners owners) {
        return owners.forgotten().barredBeds().entrySet().stream()
            .map(entry -> ToolJson.object("id", entry.getKey(), "barredBeds", entry.getValue())).toList();
    }
}
