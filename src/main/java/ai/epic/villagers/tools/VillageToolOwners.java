package ai.epic.villagers.tools;

import ai.epic.core.api.ApiVersion;
import ai.epic.villagers.defence.VillagerVillageDefence;
import ai.epic.villagers.population.VillagerForgottenVillages;
import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.runtime.VillagerActivityLogger;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.service.VillagerResidentProfiles;
import ai.epic.villagers.storage.VillagerDatabase;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.World;

/**
 * The owners the AI tools ask: the objects behind {@code /epicaivillagers} and the public services, handed over by the
 * plugin when it has made them all, so that a tool and a command cannot disagree.
 *
 * <p>All of them belong to the server thread, on which every operation but {@code village_records} runs; that one opens a
 * read-only connection of its own ({@link ai.epic.villagers.storage.VillagerVillageRecords}). The reads leave them as they
 * are; only {@link ActivityLogChange}, {@link ForgetVillageChange} and {@link PardonPlayerChange} call methods that change
 * something, once their plan is applied.</p>
 *
 * @param pluginVersion the running version of this plugin
 * @param coreApi the API version EpicAI-Core reported at enable
 * @param database the plugin's database
 * @param roster the recorded residents
 * @param profiles the same residents with their villages
 * @param replacements the replacements still owed
 * @param parking whether residents live in Core
 * @param forgotten the villages that were forgotten, and what forgetting one more would do
 * @param defence what villages hold against players, and how a player is found and named
 * @param bedless residents whose bed's block, where loaded, is no bed any more
 * @param villageNames the name a consumer gave a village, by key
 * @param worlds a loaded world by ID, null for one that is not
 * @param runtime what the running behaviours know, empty while they do not run
 * @param activityLog the residents' activity lines in the server log, with their switch
 * @param clock the time now in milliseconds since the epoch
 */
public record VillageToolOwners(
    String pluginVersion,
    ApiVersion coreApi,
    VillagerDatabase database,
    VillagerResidentRoster roster,
    VillagerResidentProfiles profiles,
    VillagerReplacementCoordinator replacements,
    VillagerResidentParking parking,
    VillagerForgottenVillages forgotten,
    VillagerVillageDefence defence,
    Supplier<List<VillagerResident>> bedless,
    Function<String, Optional<String>> villageNames,
    Function<UUID, World> worlds,
    Supplier<Optional<VillagerRuntimeReads>> runtime,
    VillagerActivityLogger activityLog,
    LongSupplier clock
) {
    /** Requires every owner: a tool that lacks one would answer with a gap instead of a reason. */
    public VillageToolOwners {
        Objects.requireNonNull(pluginVersion, "pluginVersion");
        Objects.requireNonNull(coreApi, "coreApi");
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(roster, "roster");
        Objects.requireNonNull(profiles, "profiles");
        Objects.requireNonNull(replacements, "replacements");
        Objects.requireNonNull(parking, "parking");
        Objects.requireNonNull(forgotten, "forgotten");
        Objects.requireNonNull(defence, "defence");
        Objects.requireNonNull(bedless, "bedless");
        Objects.requireNonNull(villageNames, "villageNames");
        Objects.requireNonNull(worlds, "worlds");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(activityLog, "activityLog");
        Objects.requireNonNull(clock, "clock");
    }

    /** @return the population state {@code /epicaivillagers status} reads */
    VillagerPopulationStatus population() {
        return VillagerPopulationStatus.read(this.roster, this.replacements, this.parking);
    }
}
