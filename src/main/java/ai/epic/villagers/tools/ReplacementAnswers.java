package ai.epic.villagers.tools;

import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.population.VillagerReplacementWaits;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.bukkit.World;

/**
 * Answers the {@code replacements} operation of the AI tools: the dead residents whose replacement has not come, with those
 * whose body Core lost and who are still to be put back, and which rule holds each ({@link VillagerReplacementWaits}). The
 * list is the one {@code /epicaivillagers status} prints. {@link ResidentAnswers} describes what is owed at one resident's
 * bed through {@link #describe}. Server-thread only, no state.
 */
final class ReplacementAnswers {
    private final VillageToolOwners owners;

    /** @param owners the owners to read */
    ReplacementAnswers(final VillageToolOwners owners) {
        this.owners = owners;
    }

    /**
     * @param input {@code limit} and {@code offset}
     * @return a page of the replacements owed
     */
    Map<String, Object> list(final ToolCatalog.Input input) {
        final VillagerPopulationStatus population = this.owners.population();
        final VillageIndex index = VillageIndex.of(this.owners);
        final List<VillageIndex.Village> villages = index.villages();
        return Paging.page("replacements", population.pending(), input, pending -> {
            final Map<String, Object> row = this.describe(pending, population);
            villages.stream()
                .filter(village -> village.residents().stream().anyMatch(resident -> resident.bedSlotKey().equals(pending.debt().bedSlotKey())))
                .findFirst().ifPresent(village -> {
                    row.put("villageId", village.id());
                    row.put("villageName", village.name().orElse(null));
                });
            return row;
        });
    }

    /**
     * Describes one replacement owed.
     *
     * @param pending the replacement
     * @param population the population state it was read with
     * @return who died, who comes, where, since when and what holds it
     */
    Map<String, Object> describe(final VillagerPopulationStatus.Pending pending, final VillagerPopulationStatus population) {
        final VillagerReplacementDebt debt = pending.debt();
        final World world = this.owners.worlds().apply(debt.owner().worldUuid());
        final List<Map<String, Object>> waits = Answers.waits(VillagerReplacementWaits.of(pending, new VillagerReplacementWaits.Facts(
            population.parking(), this.owners.clock().getAsLong(), world == null ? OptionalLong.empty() : OptionalLong.of(world.getFullTime()))));
        final Map<String, Object> row = ToolJson.object("bedId", debt.bedSlotKey(), "deceased", debt.deceasedName(),
            "replacement", debt.replacementName(), "replacementId", debt.replacementId().toString(), "sameCharacter", debt.restore(),
            "role", debt.owner().professionId(), "gender", debt.owner().genderId(), "schedule", Answers.word(debt.scheduleKind()),
            "bed", Answers.bed(debt.owner(), this.owners.worlds()), "recordedAt", Instant.ofEpochMilli(debt.recordedAtMillis()).toString(),
            "eligibleAt", Instant.ofEpochMilli(debt.eligibleAtMillis()).toString(), "bodyAskedFor", debt.provisioningStarted(),
            "lastRefusal", pending.lastRefusal().orElse(null), "waiting", waits);
        if (waits.isEmpty()) {
            row.put("waitingNote", "No rule read here holds it: the next pass may try it.");
        }
        return row;
    }
}
