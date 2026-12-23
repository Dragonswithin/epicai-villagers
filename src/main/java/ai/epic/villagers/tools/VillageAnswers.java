package ai.epic.villagers.tools;

import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.runtime.VillagerVillageAlert;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.runtime.VillagerVillageFood;
import ai.epic.villagers.runtime.VillagerWallPlans;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Answers the {@code villages} and {@code village} operations of the AI tools: where the villages are, who lives in them,
 * whether they are awake, and what one has, lacks and still has to do.
 *
 * <p>Who lives where comes from the recorded residents, so a village is listed while none of it is loaded. Stores, food,
 * alarm and open work come from the running behaviours ({@link VillagerRuntimeReads}), which know observed villages only;
 * what was not read is named in {@code notKnown}. Server-thread only, one instance for each catalog, no state.</p>
 */
final class VillageAnswers {
    /** Residents without a bed named in one answer. */
    private static final int MAX_WITHOUT_BED = 25;
    private static final String UNOBSERVED = "none of its residents has a living body that Core reports in a loaded world";

    private final VillageToolOwners owners;

    /** @param owners the owners to read */
    VillageAnswers(final VillageToolOwners owners) {
        this.owners = owners;
    }

    /**
     * @param input {@code limit} and {@code offset}
     * @return a page of the villages, with the runtime's state
     */
    Map<String, Object> list(final ToolCatalog.Input input) {
        final RuntimeState state = RuntimeState.of(this.owners);
        final Map<String, VillagerRuntimeReads.Sight> sights = this.sights();
        final Set<String> owed = this.owedBeds();
        final Map<String, Object> answer = Paging.page("villages", VillageIndex.of(this.owners).villages(), input,
            village -> this.summary(village, state, Optional.ofNullable(sights.get(village.id())), owed));
        answer.put("state", state.word());
        answer.put("why", state.why());
        return answer;
    }

    /**
     * @param input {@code village}
     * @return that village
     * @throws ToolFailure when no village, or several, are called so
     */
    Map<String, Object> one(final ToolCatalog.Input input) throws ToolFailure {
        final VillageIndex.Village village = VillageIndex.of(this.owners).find(input.text("village"), this.owners);
        final RuntimeState state = RuntimeState.of(this.owners);
        final Optional<VillagerRuntimeReads.Sight> sight = Optional.ofNullable(this.sights().get(village.id()));
        final Map<String, Object> answer = this.summary(village, state, sight, this.owedBeds());
        sight.flatMap(VillagerRuntimeReads.Sight::alarm).ifPresent(alarm -> answer.put("alarmHoldsForTicks", alarm.holdsForTicks()));
        answer.put("residentsByRole", village.residents().stream()
            .collect(Collectors.groupingBy(VillagerResidentProfile::professionId, TreeMap::new, Collectors.summingInt(resident -> 1))));
        answer.put("beds", this.beds(village));
        final List<String> notKnown = new ArrayList<>();
        final Optional<VillagerRuntimeReads.VillageWork> work = this.owners.runtime().get().flatMap(runtime -> runtime.village(village.id()));
        if (work.isPresent()) {
            work(answer, work.orElseThrow(), notKnown);
        } else {
            notKnown.add("Its stores, food, alarm and open work: " + (state.working() ? UNOBSERVED + "." : state.why()));
        }
        answer.put("notKnown", notKnown);
        return answer;
    }

    private Map<String, VillagerRuntimeReads.Sight> sights() {
        return this.owners.runtime().get().map(VillagerRuntimeReads::villages).orElse(Map.of());
    }

    /** The beds whose resident waits for a replacement. */
    private Set<String> owedBeds() {
        return this.owners.population().pending().stream().map(VillagerPopulationStatus.Pending::debt)
            .map(debt -> debt.bedSlotKey()).collect(Collectors.toSet());
    }

    private Map<String, Object> summary(
        final VillageIndex.Village village, final RuntimeState state, final Optional<VillagerRuntimeReads.Sight> sight, final Set<String> owed
    ) {
        final List<VillageBedOwnerKey> beds = village.residents().stream()
            .map(resident -> VillageBedOwnerKey.parse(resident.ownerKey()).orElseThrow()).toList();
        final double[] middle = VillagerVillageClusterSupport.middle(beds);
        final Map<String, Object> summary = ToolJson.object("id", village.id(), "name", village.name().orElse(null));
        summary.putAll(Answers.world(beds.getFirst().worldUuid(), this.owners.worlds()));
        summary.put("x", (int) Math.floor(middle[0]));
        summary.put("y", (int) Math.floor(middle[1]));
        summary.put("z", (int) Math.floor(middle[2]));
        summary.put("population", beds.size());
        summary.put("pendingReplacements", (int) beds.stream().filter(bed -> owed.contains(bed.bedSlotKey())).count());
        summary.put("observedResidents", sight.map(VillagerRuntimeReads.Sight::observed).orElse(0));
        summary.put("activeResidents", sight.map(VillagerRuntimeReads.Sight::active).orElse(0));
        summary.put("awake", state.working() && sight.isPresent());
        if (!state.working()) {
            summary.put("notAwakeBecause", state.why());
        } else if (sight.isEmpty()) {
            summary.put("notAwakeBecause", "Nobody is directed there: " + UNOBSERVED + ".");
        }
        summary.put("alarm", sight.map(seen -> seen.alarm().map(VillageAnswers::cause).orElse("none")).orElse(null));
        return summary;
    }

    private static String cause(final VillagerVillageAlert.Alarm alarm) {
        return alarm.raid() ? "raid" : "threats";
    }

    private Map<String, Object> beds(final VillageIndex.Village village) {
        final Set<String> slots = village.residents().stream().map(VillagerResidentProfile::bedSlotKey).collect(Collectors.toSet());
        final List<VillagerResident> without = this.owners.bedless().get().stream()
            .filter(resident -> slots.contains(resident.bedSlotKey())).toList();
        return ToolJson.object("recorded", slots.size(), "residentsWithoutBed", without.size(),
            "withoutBed", without.stream().limit(MAX_WITHOUT_BED).map(resident -> {
                final Map<String, Object> lost = ToolJson.object("resident", resident.identityName(), "residentId", resident.identityId().toString());
                lost.putAll(Answers.bed(resident.owner(), this.owners.worlds()));
                return lost;
            }).toList());
    }

    private static void work(final Map<String, Object> answer, final VillagerRuntimeReads.VillageWork work, final List<String> notKnown) {
        final VillagerVillageFood food = work.food();
        answer.put("residentsByPhase", work.phases());
        answer.put("guardsOnDuty", work.onDuty());
        answer.put("stores", ToolJson.object("chests", food.chests(), "chestsNotLoaded", food.chestsUnread(),
            "itemKinds", work.stored().size(), "items", Answers.items(work.stored())));
        answer.put("food", food(food));
        answer.put("openWork", openWork(work, notKnown));
        if (food.chestsUnread() > 0) {
            notKnown.add("What " + food.chestsUnread() + " of its " + food.chests() + " chests hold: their chunks are not loaded.");
        }
        if (food.bodiesRead() < food.residents()) {
            notKnown.add("What " + (food.residents() - food.bodiesRead()) + " of its residents carry: Core has no body to read.");
        }
        if (food.fields().loaded() < food.fields().cells()) {
            notKnown.add("How " + (food.fields().cells() - food.fields().loaded()) + " of its " + food.fields().cells()
                + " field cells stand: their chunks are not loaded.");
        }
    }

    private static Map<String, Object> food(final VillagerVillageFood food) {
        final var fields = food.fields();
        return ToolJson.object("lacksFirst", food.lacksFirst(), "chestFood", food.chestFood(), "chestWheat", food.chestWheat(),
            "carriedFood", food.carriedFood(), "atTheEdgeOfStarving", food.atTheEdge(), "starvingWithNoFood", food.starving(),
            "farmers", food.farmers(), "crafters", food.crafters(), "hoes", food.hoes(), "hoesOfOthers", food.hoesElsewhere(),
            "seeds", food.seeds(), "wood", food.wood(),
            "fields", ToolJson.object("cells", fields.cells(), "nearVillageHeight", fields.near(), "loaded", fields.loaded(),
                "sown", fields.sown(), "ripe", fields.ripe(), "open", fields.open(), "trampled", fields.trampled()));
    }

    private static Map<String, Object> openWork(final VillagerRuntimeReads.VillageWork work, final List<String> notKnown) {
        if (work.pieces() == 0) {
            notKnown.add("What its buildings miss: no building plan of it is recorded yet.");
        } else if (work.plan().isEmpty()) {
            notKnown.add("What its buildings miss: its plan has not been checked since the start.");
        }
        if (work.plotsLack().isEmpty()) {
            notKnown.add("What its unbuilt farm plots lack: the chunk at its centre is not loaded.");
        }
        if (work.trees().isEmpty()) {
            notKnown.add("Its trees: its woods have not been read yet.");
        }
        if (work.wishlistsUnread() > 0) {
            notKnown.add("The tools that " + work.wishlistsUnread() + " of its residents lack: their wishlists cannot be read now.");
        }
        return ToolJson.object(
            "buildings", work.plan().map(plan -> ToolJson.object("pieces", plan.pieces(), "keptUp", plan.tracked(), "houses", plan.houses(),
                "missingBlocks", plan.missing(), "repairableNow", plan.repairableNow())).orElseGet(() -> ToolJson.object("pieces", work.pieces())),
            "ground", ToolJson.object("cellsToMend", work.groundToMend(), "startableNow", work.groundMendable()),
            "itemsForRepairs", work.repairItems().stream().map(item -> item.value()).sorted().toList(),
            "farmPlots", ToolJson.object("laidOut", work.food().plots(), "built", work.food().plotsBuilt(),
                "waitsForFrame", work.frameWait().map(String::strip).orElse(null),
                "unbuilt", work.plotsLack().map(lines -> lines.stream().map(String::strip).toList()).orElse(null)),
            "pits", work.pits().stream().map(pit -> ToolJson.object("x", pit.x(), "y", pit.y(), "z", pit.z(), "cellsDone", pit.cellsDone(),
                "cells", pit.cells(), "spent", pit.spent())).toList(),
            "wall", work.wall().map(VillagerWallPlans::summary).orElse(null),
            "trees", Answers.orNull(work.trees()),
            "toolsLacked", work.toolsLacked()
        );
    }
}
