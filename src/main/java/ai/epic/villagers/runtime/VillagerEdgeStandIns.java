package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Names, for a village whose every farmer is held at the edge of starving, one resident who stands in for the
 * harvest and the bread until a farmer is above the edge again (Minds, 2026-11-13). A resident at the edge does no
 * work at all ("Stop and wait at the edge"), and who farms is fixed by role, so ripe wheat stood
 * beside starving people until the farmer died and a fed replacement came; the maintainer's word is that nobody at the edge
 * works, not that nobody else may.
 *
 * <p>Each pass, a village is in that state when at least one resident farms for it
 * ({@link VillagerFarmWorkCoordinator#farms}) and every one who does is at the edge, or when nobody farms for it at
 * all and it has a field (Minds, 2026-11-13: live, the village at 775:63:1032 had "0 who farm", its farmer dead and
 * the replacement not yet come, and every other resident a crafter, a miner or a guard, so no stand-in farmer
 * either). Its stand-in is then one
 * resident of it who is not at the edge and is neither a guard nor a crop farmer, or in a village of guards only a
 * guard (Minds, 2026-11-14, as director): one already standing in is kept while that holds and it is awake, or no
 * other able one is; else the first by whether it is awake (one that is, first), whether it is on duty (one that is
 * not, first), whether it starves (one that does not, first), whether it has a
 * craft or the mine to mind (one that has not, first), and its actor id. A village with nobody such has none. A guard
 * standing in walks no patrol while it does, and may work a field on duty (the host and
 * {@link VillagerFarmWorkCoordinator}). The stand-in
 * is told to {@link VillagerFarmWorkCoordinator#harvestStandIns}, which lets it harvest ripe cells near the
 * village's height, to {@link VillagerCrafting#standInBakers}, which lets it bake where no baker lives, and with
 * the farmers it stands in for to {@link VillagerGifts#feedFirst}, which hands them its food first; this
 * owner decides only who. The start and the end are each a plain line. Memory only: a restart names stand-ins
 * anew. Server-thread only.</p>
 */
final class VillagerEdgeStandIns {
    private final Logger logger;
    private final Map<String, ActorId> standIns = new HashMap<>();
    /** The farmers at the edge each stand-in stands in for, as of the last pass. */
    private final Map<ActorId, Set<ActorId>> farmersOf = new HashMap<>();

    /** @param logger where a stand-in's start and end are said */
    VillagerEdgeStandIns(final Logger logger) {
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    /**
     * Names or releases each village's stand-in.
     *
     * @param capture the resident capture
     * @param edge residents at the edge of starving, asleep or awake; a farmer gone to bed at the edge is still at it
     * @param starving residents that starve with nothing to eat
     * @param hasField whether a village, by key, has a known field cell; one with nobody who farms and no field needs nobody
     */
    void tick(
        final VillagerResidentCapture capture,
        final Set<ActorId> edge,
        final Set<ActorId> starving,
        final Predicate<String> hasField
    ) {
        if (!capture.complete()) {
            return;
        }
        this.farmersOf.clear();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
            final List<VillagerResidentView> farmers = residents.stream().filter(view -> VillagerFarmWorkCoordinator.farms(view, capture)).toList();
            final boolean needed = farmers.isEmpty() ? hasField.test(key) : farmers.stream().allMatch(view -> edge.contains(view.actorId()));
            final ActorId current = this.standIns.get(key);
            if (!needed) {
                if (current != null) {
                    this.standIns.remove(key);
                    this.logger.info("Village " + key + "'s stand-in for its harvest and bread is released: "
                        + (farmers.isEmpty() ? "it has no field left" : "a resident who farms for it is at work and above the edge of starving") + ".");
                }
                continue;
            }
            // A village of guards only has a guard stand in, one off duty first (Minds, 2026-11-14, as director: at 775 three
            // guards starved beside 28 wheat in their chest, a guard never standing in).
            final boolean onlyGuards = !residents.isEmpty()
                && residents.stream().allMatch(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId()));
            final List<VillagerResidentView> able = residents.stream()
                .filter(view -> !edge.contains(view.actorId()) && (onlyGuards || !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                    && !VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()))
                .toList();
            // One standing in is kept while it is able, unless it is not awake and another able one is (Minds' scout,
            // 2026-11-14: 775's stand-in was a night guard, asleep all day).
            final boolean anotherAwake = able.stream().anyMatch(view -> !view.actorId().equals(current) && view.phase() == VillagerDailyPhase.ACTIVE);
            if (current != null && able.stream().anyMatch(view -> view.actorId().equals(current)
                && (view.phase() == VillagerDailyPhase.ACTIVE || !anotherAwake))) {
                this.farmersOf.put(current, farmers.stream().map(VillagerResidentView::actorId).collect(java.util.stream.Collectors.toSet()));
                continue;
            }
            final Optional<VillagerResidentView> chosen = able.stream().min(
                Comparator.comparing((VillagerResidentView view) -> view.phase() != VillagerDailyPhase.ACTIVE)
                    .thenComparing(view -> view.onDuty())
                    .thenComparing(view -> starving.contains(view.actorId()))
                    .thenComparing(view -> VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId()) || "miner".equals(view.professionId())
                        || VillagerCraftingRules.standInCrafter(view, capture) || VillagerQuarry.standInMiner(view, capture))
                    .thenComparing(view -> view.actorId().toString()));
            if (chosen.isEmpty()) {
                if (current != null) {
                    this.standIns.remove(key);
                    this.logger.info("Village " + key + " has nobody left to stand in for its harvest: everyone but its guards is at the edge of starving.");
                }
                continue;
            }
            this.standIns.put(key, chosen.orElseThrow().actorId());
            this.farmersOf.put(chosen.orElseThrow().actorId(), farmers.stream().map(VillagerResidentView::actorId).collect(java.util.stream.Collectors.toSet()));
            this.logger.info(chosen.orElseThrow().resident().identityName() + " stands in for village " + key + "'s harvest and bread: "
                + (farmers.isEmpty() ? "nobody farms for it, its farmer's bed being empty or nobody free to farm in a farmer's place." : farmers.stream().map(view -> view.resident().identityName()).toList() + ", who farm" + (farmers.size() == 1 ? "s" : "")
                + " for it, " + (farmers.size() == 1 ? "is" : "are") +  " at the edge of starving."));
        }
        this.standIns.keySet().retainAll(capture.villages().keySet());
    }

    /** @return each village's stand-in for its harvest and bread, by village key */
    Map<String, ActorId> standIns() {
        return Map.copyOf(this.standIns);
    }

    /** @return the farmers at the edge each stand-in stands in for, whom its food goes to first ({@link VillagerGifts#feedFirst}) */
    Map<ActorId, Set<ActorId>> feeds() {
        return Map.copyOf(this.farmersOf);
    }

    /** Forgets every stand-in. */
    void stop() {
        this.farmersOf.clear();
        this.standIns.clear();
    }
}
