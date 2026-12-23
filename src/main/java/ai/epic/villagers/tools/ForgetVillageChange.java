package ai.epic.villagers.tools;

import ai.epic.villagers.population.VillagerForgetOutcome;
import ai.epic.villagers.population.VillagerForgottenVillages;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.storage.VillagerVillageForget;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Plans and makes the change {@code forget_village}, which nothing can undo: a village is given up as
 * {@code /epicaivillagers forget <village ID> <fingerprint>} gives it up, through the same
 * {@link VillagerForgottenVillages#outcome} and {@link VillagerForgottenVillages#forget}.
 *
 * <p>The state before counts everyone, the replacements owed and the debts to players that are dropped, and lists the first
 * {@value #LISTED} of each, whoever is removed for good before those who leave. So the plan of a large village too stays
 * under {@link ToolMcp#MAX_READ}; {@code notListed} says how many more there are and which read has them. It carries the
 * fingerprint that the command prints, so nobody passes it on, and a second one over every row, listed or not: whatever
 * changed meanwhile refuses the plan. What the removed carry changes by itself while they work; the effect says that it goes
 * with them and does not list it.</p>
 *
 * <p>A village that is forgotten already is refused. After the change the village is read again: somebody left behind, or
 * somebody whose journey did not begin, breaks it off. The owner's log line names everyone and every debt that was dropped.
 * Server thread only.</p>
 */
final class ForgetVillageChange {
    /** How many names of one kind the effect gives; the state before lists more. */
    private static final int NAMED = 12;
    /**
     * How many residents, how many replacements and how many debts the state before lists. Three full lists make a plan of
     * 20,000 to 25,000 characters, less than half of {@link ToolMcp#MAX_READ}, which leaves room for long names.
     */
    static final int LISTED = 50;

    private final VillageToolOwners owners;

    /** @param owners the owners of the forgotten villages, of the villages' names and of the players' */
    ForgetVillageChange(final VillageToolOwners owners) {
        this.owners = owners;
    }

    /**
     * Looks at what forgetting a village would do, without touching it.
     *
     * @param input holds {@code village}, its exact ID
     * @return the permanent change with what becomes of everyone
     * @throws ToolFailure when no village is kept under that ID, or it is forgotten already
     * @throws IOException when the database cannot be read
     */
    ToolCatalog.Change plan(final ToolCatalog.Input input) throws ToolFailure, IOException {
        final String village = input.text("village");
        final int barred = this.barred(village);
        if (barred > 0) {
            throw new ToolFailure(ToolFailure.Code.REFUSED, "That village is forgotten already: " + barred + " of its beds take nobody. "
                + "/epicaivillagers forget restore " + village + " frees them, and brings nobody back.");
        }
        final VillagerForgetOutcome expected = this.outcome(village);
        return ToolCatalog.Change.permanent(this.effect(expected), this.shown(expected), () -> {
            final VillagerForgetOutcome done = this.owners.forgotten().forget(village, expected.scope().fingerprint());
            final VillagerForgetOutcome left = this.outcome(village);
            if (!done.equals(expected) || !left.scope().identities().isEmpty()) {
                throw new IllegalStateException("The village is forgotten, but not everybody fared as planned; the log line about it says how");
            }
            return this.shown(left);
        });
    }

    private int barred(final String village) {
        return this.owners.forgotten().barredBeds().getOrDefault(village, 0);
    }

    private VillagerForgetOutcome outcome(final String village) throws ToolFailure, IOException {
        return this.owners.forgotten().outcome(village).orElseThrow(() -> new ToolFailure(ToolFailure.Code.NOT_FOUND,
            "No bed is kept under that village ID. The villages operation gives the exact ID, and the name is not enough here. A village "
                + "founded just now is kept within seconds."));
    }

    private Map<String, Object> shown(final VillagerForgetOutcome outcome) {
        final String village = outcome.scope().village();
        final int barred = this.barred(village);
        final int removed = outcome.removed().size();
        // Whoever is lost comes first, so that a full list leaves out those who only move.
        final List<Map<String, Object>> residents = Stream.concat(outcome.removed().stream(), outcome.travelling().stream())
            .map(this::shown).toList();
        final List<Map<String, Object>> replacements = outcome.replacements().stream()
            .map(debt -> ToolJson.object("deceased", debt.deceasedName(), "replacement", debt.replacementName())).toList();
        final List<Map<String, Object>> debts = outcome.dropped().stream().map(debt -> this.shown(debt, outcome)).toList();
        return ToolJson.object("villageId", village, "villageName", this.name(village), "fingerprint", outcome.scope().fingerprint(),
            "fingerprintOfAll", fingerprint(List.of(residents, replacements, debts)),
            "beds", outcome.scope().beds().size(), "bedsThatTakeNobody", barred,
            "counts", ToolJson.object("removedForGood", removed, "leaving", residents.size() - removed,
                "replacementsOwed", replacements.size(), "debtsToPlayers", debts.size()),
            "residents", first(residents), "replacementsOwed", first(replacements), "debtsToPlayers", first(debts),
            "notListed", notListed(removed, residents.size(), replacements.size(), debts.size()),
            "savedRecords", barred > 0 ? "deleted at the next server start" : "kept");
    }

    private static List<Map<String, Object>> first(final List<Map<String, Object>> rows) {
        return rows.stream().limit(LISTED).toList();
    }

    /** A short token over all rows: a plan is compared by what it shows, and it does not show the rows beyond the lists. */
    private static String fingerprint(final List<List<Map<String, Object>>> rows) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(ToolJson.write(rows).getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (final NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** How many the lists leave out, and which read has them. */
    private static List<String> notListed(final int removed, final int residents, final int replacements, final int debts) {
        final List<String> says = new ArrayList<>();
        if (residents > LISTED) {
            says.add(count(residents - LISTED, "more resident") + ", " + Math.max(0, removed - LISTED) + " of them removed for good. The "
                + "residents operation with this village's ID lists everyone.");
        }
        if (replacements > LISTED) {
            says.add(count(replacements - LISTED, "more replacement") + " owed. The replacements operation lists them with those of other "
                + "villages.");
        }
        if (debts > LISTED) {
            says.add(count(debts - LISTED, "more dropped debt") + ". The village_records operation with this village's ID and the table "
                + "obligations lists them, with what those who leave owe.");
        }
        return says;
    }

    private Map<String, Object> shown(final VillagerForgetOutcome.Fate fate) {
        final VillagerResident resident = fate.resident();
        final String to = fate.goesTo().orElse(null);
        return ToolJson.object("id", resident.identityId().toString(), "name", resident.identityName(), "role", resident.owner().professionId(),
            "goesTo", to, "goesToName", to == null ? null : this.name(to), "removedBecause", to == null ? fate.reason() : null);
    }

    private Map<String, Object> shown(final VillagerVillageForget.Owed debt, final VillagerForgetOutcome outcome) {
        return ToolJson.object("residentId", debt.identity(), "resident", outcome.fates().stream().map(VillagerForgetOutcome.Fate::resident)
                .filter(resident -> resident.identityId().toString().equals(debt.identity())).map(VillagerResident::identityName)
                .findFirst().orElse(null),
            "playerId", debt.player(), "player", this.owners.defence().players().name(UUID.fromString(debt.player())),
            "item", debt.item(), "amount", debt.amount());
    }

    private String name(final String village) {
        return this.owners.villageNames().apply(village).orElse(null);
    }

    private String effect(final VillagerForgetOutcome expected) {
        final String village = expected.scope().village();
        final List<String> says = new ArrayList<>();
        says.add("Forgets " + this.called(village) + ". Its " + count(expected.scope().beds().size(), "bed") + ", and any within "
            + (int) VillagerVillageClusterSupport.CLUSTER_LINK_BLOCKS + " blocks that no other village has, take nobody any more; no block "
            + "changes.");
        final Map<String, Long> journeys = expected.travelling().stream()
            .collect(Collectors.groupingBy(fate -> fate.goesTo().orElseThrow(), TreeMap::new, Collectors.counting()));
        if (!journeys.isEmpty()) {
            final List<String> parties = new ArrayList<>();
            journeys.forEach((to, residents) -> parties.add(residents + " for " + this.called(to)));
            says.add("Leaving with all they carry and owe, to live as guests until they have a bed: " + Answers.listed(parties) + ".");
        }
        if (expected.scope().identities().isEmpty()) {
            says.add("Nobody lives there.");
        }
        final List<VillagerForgetOutcome.Fate> removed = expected.removed();
        if (!removed.isEmpty()) {
            final Map<String, List<String>> why = new LinkedHashMap<>();
            removed.forEach(fate -> why.computeIfAbsent(fate.reason(), reason -> new ArrayList<>()).add(fate.resident().identityName()));
            says.add("Removed for good with everything they carry: " + why.entrySet().stream()
                .map(group -> names(group.getValue()) + " (" + group.getKey() + ")").collect(Collectors.joining("; ")) + ".");
        }
        if (!expected.replacements().isEmpty()) {
            says.add("Nobody comes any more to replace "
                + names(expected.replacements().stream().map(VillagerReplacementDebt::deceasedName).toList()) + ".");
        }
        if (!expected.dropped().isEmpty()) {
            says.add("What the removed owe players is dropped: " + count(expected.dropped().size(), "debt") + ", "
                + (expected.dropped().size() > LISTED ? "the first " + LISTED + " " : "") + "listed under debtsToPlayers.");
        }
        says.add("The village's saved records are deleted at the next server start. Only the beds can be freed again, with "
            + "/epicaivillagers forget restore " + village + ".");
        return String.join(" ", says);
    }

    private String called(final String village) {
        return Answers.village(village, this.owners.villageNames());
    }

    private static String names(final List<String> all) {
        if (all.size() <= NAMED) {
            return Answers.listed(all);
        }
        final List<String> first = new ArrayList<>(all.subList(0, NAMED));
        first.add(all.size() - NAMED + " more");
        return Answers.listed(first);
    }

    private static String count(final int number, final String noun) {
        return number + " " + noun + (number == 1 ? "" : "s");
    }
}
