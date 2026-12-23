package ai.epic.villagers.tools;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerWait;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Answers the {@code residents} and {@code resident} operations of the AI tools: who lives in a village with which role
 * and what each does now, and for one resident everything that explains it: its body, plans, wants, what it carries and the
 * rules that keep it waiting.
 *
 * <p>Who there is comes from the roster, as in {@code /epicaivillagers residents}; what one wants and carries is what
 * {@code /epicaivillagers wishes} prints, with what of that it has set aside for a player or a store, since its wants do
 * not count it; the rest comes from the running behaviours ({@link VillagerRuntimeReads}). A dead resident stays in the
 * roster until its replacement lives, and one whose body Core lost until that is put back; both are described with what is
 * owed at their bed ({@link ReplacementAnswers#describe}), and one an unpark could not bring back yet with its tries
 * ({@link Answers#missing}). Server-thread only, one instance for each catalog, no state.</p>
 */
final class ResidentAnswers {
    /** Said when no rule was found, since a job has rules of its own. */
    private static final String NOTHING_HOLDS = "None of the rules read here holds it. A rule inside one job may, such as a builder's "
        + "wait for a block: the village operation names the village's open work.";

    private final VillageToolOwners owners;
    private final ReplacementAnswers replacements;

    /**
     * @param owners the owners to read
     * @param replacements describes what is owed at the bed of a resident without a body
     */
    ResidentAnswers(final VillageToolOwners owners, final ReplacementAnswers replacements) {
        this.owners = owners;
        this.replacements = replacements;
    }

    /**
     * @param input {@code village} and {@code role}, both optional, {@code limit} and {@code offset}
     * @return a page of the residents, with the runtime's state
     * @throws ToolFailure when the village is not known, or nobody there has that role
     */
    Map<String, Object> list(final ToolCatalog.Input input) throws ToolFailure {
        final VillageIndex index = VillageIndex.of(this.owners);
        final List<VillagerResidentProfile> there = input.text("village") == null
            ? index.villages().stream().flatMap(village -> village.residents().stream()).toList()
            : index.find(input.text("village"), this.owners).residents();
        final List<VillagerResidentProfile> chosen = ofRole(there, input.text("role"));
        final List<VillagerResidentProfile> page = chosen.stream().skip(input.integer("offset")).limit(input.integer("limit")).toList();
        final RuntimeState state = RuntimeState.of(this.owners);
        final Map<ActorId, VillagerRuntimeReads.Doing> doing = this.owners.runtime().get()
            .map(runtime -> runtime.doing(page.stream().map(VillagerResidentProfile::actorId).toList())).orElse(Map.of());
        final VillagerPopulationStatus population = this.owners.population();
        final Map<String, Object> answer = Paging.of("residents", page.stream().map(profile -> {
            final Map<String, Object> row = this.who(profile);
            row.put("replacementOwed", owed(profile.bedSlotKey(), population).isPresent());
            row.put("missingSinceUnpark", missing(profile.identityId(), population).isPresent());
            doing(row, Optional.ofNullable(doing.get(profile.actorId())), state);
            return row;
        }).toList(), chosen.size(), input);
        answer.put("state", state.word());
        answer.put("why", state.why());
        return answer;
    }

    /**
     * @param input {@code resident}
     * @return that resident
     * @throws ToolFailure when nobody, or several, are called so
     */
    Map<String, Object> one(final ToolCatalog.Input input) throws ToolFailure {
        final VillagerResident resident = this.find(input.text("resident"));
        final VillagerResidentProfile profile = this.owners.profiles().of(resident);
        final RuntimeState state = RuntimeState.of(this.owners);
        final Optional<VillagerRuntimeReads.ResidentState> read = this.owners.runtime().get().map(runtime -> runtime.resident(resident));
        final Map<String, Object> answer = this.who(profile);
        answer.put("roleName", profile.professionDisplayName());
        answer.put("gender", profile.genderId());
        answer.put("schedule", Answers.word(profile.scheduleKind()));
        answer.put("actorId", profile.actorId().toString());
        answer.put("bed", Answers.bed(resident.owner(), this.owners.worlds()));
        answer.put("recordedAt", Instant.ofEpochMilli(profile.createdAtMillis()).toString());
        doing(answer, read.map(VillagerRuntimeReads.ResidentState::doing), state);
        answer.put("body", this.body(read));
        final List<String> notKnown = new ArrayList<>();
        answer.put("plans", this.plans(read, notKnown));
        answer.put("food", read.map(seen -> Answers.orNull(seen.food())).orElse(null));
        answer.put("carries", read.flatMap(VillagerRuntimeReads.ResidentState::carried).map(Answers::items).orElse(null));
        answer.put("setAside", read.filter(seen -> seen.carried().isPresent()).map(seen -> Answers.items(seen.setAside())).orElse(null));
        answer.put("wants", wants(read, notKnown));
        if (read.isPresent() && read.orElseThrow().carried().isEmpty()) {
            notKnown.add("What it carries: Core has no body of it to read.");
        }
        if (read.isPresent() && read.orElseThrow().food().isEmpty()) {
            notKnown.add("Its food: Core cannot read it now.");
        }
        if (read.isEmpty()) {
            notKnown.add("Its body, plans, food, wants and what it carries: " + state.why());
        }
        final List<VillagerWait> waits = read.map(VillagerRuntimeReads.ResidentState::waits).orElseGet(() -> List.of(new VillagerWait(
            "Nobody is directed while the Villagers runtime does not run.", state.word(),
            "the plugin's runtime starts; the server log says why it did not")));
        answer.put("waiting", Answers.waits(waits));
        if (waits.isEmpty()) {
            answer.put("waitingNote", NOTHING_HOLDS);
        }
        final VillagerPopulationStatus population = this.owners.population();
        answer.put("replacementOwed", owed(resident.bedSlotKey(), population)
            .map(pending -> this.replacements.describe(pending, population)).orElse(null));
        answer.put("missingSinceUnpark", missing(resident.identityId(), population)
            .map(missing -> Answers.missing(missing, this.owners.worlds())).orElse(null));
        answer.put("notKnown", notKnown);
        return answer;
    }

    private VillagerResident find(final String given) throws ToolFailure {
        final Optional<UUID> id = id(given);
        final List<VillagerResident> found = id.isPresent()
            ? this.owners.roster().all().stream().filter(resident -> resident.identityId().equals(id.orElseThrow())
                || resident.actorId().value().equals(id.orElseThrow())).toList()
            : this.owners.roster().named(given);
        if (found.isEmpty()) {
            throw new ToolFailure(ToolFailure.Code.NOT_FOUND, "No recorded resident has that name or ID. The residents operation lists them.");
        }
        if (found.size() > 1) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, found.size() + " residents are called " + given + ". Give one ID: "
                + found.stream().map(resident -> resident.identityId() + " (" + resident.owner().professionId() + ")")
                    .collect(Collectors.joining(", ")));
        }
        return found.getFirst();
    }

    private static Optional<UUID> id(final String given) {
        try {
            return Optional.of(UUID.fromString(given));
        } catch (final IllegalArgumentException aName) {
            return Optional.empty();
        }
    }

    private static List<VillagerResidentProfile> ofRole(final List<VillagerResidentProfile> residents, final String role) throws ToolFailure {
        if (role == null) {
            return residents;
        }
        final String wanted = role.toLowerCase(Locale.ROOT);
        final List<VillagerResidentProfile> chosen = residents.stream().filter(resident -> resident.professionId().equals(wanted)).toList();
        if (chosen.isEmpty()) {
            throw new ToolFailure(ToolFailure.Code.NOT_FOUND, "No recorded resident there has the role " + wanted + ". Roles there: "
                + residents.stream().map(VillagerResidentProfile::professionId).distinct().sorted().collect(Collectors.joining(", ")));
        }
        return chosen;
    }

    /** What is owed at a bed: another character for a dead one, or the same one again where Core lost its body. */
    private static Optional<VillagerPopulationStatus.Pending> owed(final String bedSlotKey, final VillagerPopulationStatus population) {
        return population.pending().stream().filter(pending -> pending.debt().bedSlotKey().equals(bedSlotKey)).findFirst();
    }

    private static Optional<VillagerMissingResident> missing(final UUID identityId, final VillagerPopulationStatus population) {
        return population.missing().stream().filter(missing -> missing.resident().identityId().equals(identityId)).findFirst();
    }

    private Map<String, Object> who(final VillagerResidentProfile profile) {
        return ToolJson.object("id", profile.identityId().toString(), "name", profile.identityName(), "role", profile.professionId(),
            "villageId", profile.villageKey(), "villageName", this.owners.villageNames().apply(profile.villageKey()).orElse(null));
    }

    /** What it does now. The task that has it is known only while passes run, since each full pass writes it down. */
    private static void doing(final Map<String, Object> row, final Optional<VillagerRuntimeReads.Doing> doing, final RuntimeState state) {
        final Optional<VillagerResidentActivity> activity = doing.flatMap(read -> read.activity().value());
        row.put("activity", activity.map(read -> Answers.word(read.occupation())).orElse(null));
        if (activity.isEmpty()) {
            row.put("activityNotKnown", doing.map(read -> reason(read.activity())).orElse(state.why()));
            return;
        }
        row.put("phase", Answers.word(activity.orElseThrow().phase()));
        row.put("onDuty", activity.orElseThrow().onDuty());
        row.put("task", state.working() ? doing.flatMap(VillagerRuntimeReads.Doing::drivenBy).orElse(null) : null);
    }

    private static String reason(final ApiResult<?> refused) {
        return refused.code() + ": " + refused.message();
    }

    private Map<String, Object> body(final Optional<VillagerRuntimeReads.ResidentState> read) {
        final Optional<VillagerResidentActivity> activity = read.flatMap(seen -> seen.doing().activity().value());
        if (activity.isEmpty()) {
            return null;
        }
        final VillagerResidentActivity seen = activity.orElseThrow();
        final Map<String, Object> body = ToolJson.object("present", seen.bodyPresent(), "state", Answers.word(seen.lifecycleState()),
            "entityId", seen.entityId().map(UUID::toString).orElse(null), "inBed", seen.inBed(),
            "visiting", seen.visitTarget().map(Answers::word).orElse(null));
        seen.position().ifPresent(at -> body.putAll(Answers.place(at, this.owners.worlds())));
        return body;
    }

    private List<Map<String, Object>> plans(final Optional<VillagerRuntimeReads.ResidentState> read, final List<String> notKnown) {
        if (read.isEmpty()) {
            return null;
        }
        final ApiResult<VillagerResidentPolicyActivity> intentions = read.orElseThrow().intentions();
        if (intentions.value().isEmpty()) {
            notKnown.add("What the last full pass planned for it: " + reason(intentions));
            return null;
        }
        return intentions.value().orElseThrow().reservations().stream().map(reservation -> {
            final Map<String, Object> plan = ToolJson.object("for", reservation.reason());
            reservation.intendedTarget().ifPresent(at -> plan.putAll(Answers.place(at, this.owners.worlds())));
            return plan;
        }).toList();
    }

    private static List<Map<String, Object>> wants(final Optional<VillagerRuntimeReads.ResidentState> read, final List<String> notKnown) {
        if (read.isEmpty()) {
            return null;
        }
        final ApiResult<List<VillagerWish>> wishes = read.orElseThrow().wishes();
        if (wishes.value().isEmpty()) {
            notKnown.add("What it wants: " + reason(wishes));
            return null;
        }
        return wishes.value().orElseThrow().stream().map(wish -> ToolJson.object("kind", Answers.word(wish.kind()),
            "purpose", Answers.word(wish.purpose()), "item", VillagerNeedsPolicy.filledBy(wish), "held", wish.held(), "wanted", wish.wanted(),
            "reason", wish.reason())).toList();
    }
}
