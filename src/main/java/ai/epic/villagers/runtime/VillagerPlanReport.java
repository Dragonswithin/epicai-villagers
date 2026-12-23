package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * The operator's report of how the villages run and what each has to do ({@code /epicaivillagers plan}, handed on by
 * {@link VillagerOperatorLevers#planSummary}): whether the passes run and who has the residents, where each village's
 * food is, its recorded plan and the ground to mend, its dirt pits, its farm plots, the tools it lacks and its trees.
 *
 * <p>{@link #passes} and {@link #work} are the counted values behind those lines, which {@link VillagerOwnerReads}
 * gives the AI tools as well, so both say the same. {@link #lines} is for the operator only: listing where a village's
 * plots could lie at water ({@link VillagerFarmWaterPlaces#places}) takes that search a step on and may record what it
 * found, so nothing that must leave no trace may call it. The owners decide everything said here; the host's captures,
 * busy sets and pass counts are read through {@link VillagerOperatorLevers.Host} at each call. Server-thread only.</p>
 */
final class VillagerPlanReport {
    private final VillagerOperatorLevers.Host host;
    private final VillagerConstruction construction;
    private final VillagerDirtPit dirtPit;
    private final VillagerFarmBuilding farmBuilding;
    private final VillagerForestWorkCoordinator forests;
    private final VillagerWishlists wishlists;
    private final VillagerActivityLogger activity;
    private final VillagerGuardPatrolCoordinator guards;
    private final VillagerFeatureRoamCoordinator roam;
    private final VillagerDailyRhythmCoordinator rhythm;
    private final VillagerFoodReport food;
    private final LongSupplier tick;

    /**
     * Creates the report over the host's owners.
     *
     * @param host the host's captures, busy sets and pass counts
     * @param construction the builders, for each village's plan
     * @param dirtPit the dirt pits
     * @param farmBuilding the farm plots
     * @param forests the foresters, for a village's trees
     * @param wishlists residents' wishlists
     * @param activity the activity log
     * @param guards the patrols
     * @param roam the strolls
     * @param rhythm the walks home and to bed
     * @param food where each village's food is and is not
     * @param tick the server tick now
     */
    VillagerPlanReport(
        final VillagerOperatorLevers.Host host,
        final VillagerConstruction construction,
        final VillagerDirtPit dirtPit,
        final VillagerFarmBuilding farmBuilding,
        final VillagerForestWorkCoordinator forests,
        final VillagerWishlists wishlists,
        final VillagerActivityLogger activity,
        final VillagerGuardPatrolCoordinator guards,
        final VillagerFeatureRoamCoordinator roam,
        final VillagerDailyRhythmCoordinator rhythm,
        final VillagerFoodReport food,
        final LongSupplier tick
    ) {
        this.host = Objects.requireNonNull(host, "host");
        this.construction = Objects.requireNonNull(construction, "construction");
        this.dirtPit = Objects.requireNonNull(dirtPit, "dirtPit");
        this.farmBuilding = Objects.requireNonNull(farmBuilding, "farmBuilding");
        this.forests = Objects.requireNonNull(forests, "forests");
        this.wishlists = Objects.requireNonNull(wishlists, "wishlists");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.guards = Objects.requireNonNull(guards, "guards");
        this.roam = Objects.requireNonNull(roam, "roam");
        this.rhythm = Objects.requireNonNull(rhythm, "rhythm");
        this.food = Objects.requireNonNull(food, "food");
        this.tick = Objects.requireNonNull(tick, "tick");
    }

    /** @return each village's plan and the ground it has to mend, a line each, for {@code /epicaivillagers plan} */
    List<String> lines() {
        final List<String> lines = new ArrayList<>(lines(this.passes()));
        // Where the food is and is not, village by village, before the plans.
        lines.addAll(this.food.lines(this.host.dutyCapture()));
        lines.addAll(this.construction.planSummary());
        lines.addAll(this.dirtPit.lines(village -> village));
        // Where each village's plots lie and where the next could lie at water, for weighing plots laid out at water.
        this.host.dutyCapture().villages().values().stream().sorted(Comparator.comparing(VillagerResidentCapture.Village::key))
            .forEach(village -> {
                lines.add(village.key() + ": farm plot places");
                lines.addAll(this.farmBuilding.waterPlaces().places(village, VillagerFarmWaterPlaces.paperGround()));
                this.farmBuilding.frameWait(village.key()).ifPresent(lines::add);
                lines.addAll(this.farmBuilding.plotsLack(village));
                lines.add(line(this.toolsLacked(village.key())));
                lines.add(this.forests.treesLine(village.key(), village.center()));
            });
        return lines;
    }

    /**
     * Reads whether the passes run and who has the residents, so an operator can tell villages that do nothing from
     * villages whose lines are not written: when a pass last began, last ran through and last rested, how many
     * failed, the residents by daily phase, and how many each owner drove at the last pass.
     *
     * @return the values now
     */
    VillagerPassStatus passes() {
        final VillagerResidentCapture capture = this.host.dutyCapture();
        final SortedMap<String, Integer> phases = new TreeMap<>();
        final SortedMap<String, Integer> sleepers = new TreeMap<>();
        int onDuty = 0;
        for (VillagerResidentView view : capture.residents()) {
            phases.merge(view.phase().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
            onDuty += view.onDuty() ? 1 : 0;
            if (view.phase() == VillagerDailyPhase.SLEEPING) {
                sleepers.merge(view.professionId() + " " + view.resident().scheduleKind().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
            }
        }
        final Map<String, Integer> driven = new LinkedHashMap<>();
        this.host.lastHolders().forEach((owner, held) -> {
            if (!held.isEmpty()) {
                driven.put(owner, held.size());
            }
        });
        return new VillagerPassStatus(
            this.ago(this.host.lastPassBegan()), this.ago(this.host.lastPassEnded()), this.ago(this.host.lastPassIdle()),
            this.host.passesFailed(), this.activity.enabled(), this.activity.tally(), capture.residents().size(), capture.complete(),
            phases, sleepers, onDuty, driven, this.host.working().size(), this.guards.activeActorIds().size(),
            this.roam.activeActorIds().size(), this.rhythm.activeActorIds().size()
        );
    }

    /**
     * Reads what one village has and has to do, leaving no trace: what {@link #lines} says of it, but for the places its
     * plots could take at water, whose listing takes a search on.
     *
     * @param village a village of the latest capture
     * @return its food, stores and open work
     */
    VillagerRuntimeReads.VillageWork work(final VillagerResidentCapture.Village village) {
        final String key = village.key();
        final VillagerResidentCapture capture = this.host.dutyCapture();
        final SortedMap<String, Integer> phases = new TreeMap<>();
        int onDuty = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (view.villageKey().equals(key)) {
                phases.merge(view.phase().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
                onDuty += view.onDuty() ? 1 : 0;
            }
        }
        final VillagerChestReads.Stock stock = this.food.stock(key);
        final int[] ground = this.construction.repairs().groundStatus(key);
        final ToolsLacked tools = this.toolsLacked(key);
        return new VillagerRuntimeReads.VillageWork(
            phases, onDuty, this.food.count(capture, village, stock), stock.contents(),
            this.construction.villagePlans().plan(key).map(recorded -> recorded.pieces().size()).orElse(0),
            this.construction.villagePlans().status(key), ground[0], ground[1], this.construction.repairs().shortItems(key),
            this.dirtPit.pits().getOrDefault(key, List.of()).stream().map(pit -> new VillagerRuntimeReads.Pit(pit.x(), pit.surfaceY(), pit.z(),
                pit.next(), ai.epic.villagers.mining.VillagerDirtPitLayout.size(), pit.spent())).toList(),
            this.construction.walls().plan(key), this.farmBuilding.frameWait(key),
            // The village's biome names the frame, and reading a biome would load its chunk.
            village.world().isChunkLoaded(village.center().getBlockX() >> 4, village.center().getBlockZ() >> 4)
                ? Optional.of(this.farmBuilding.plotsLack(village)) : Optional.empty(),
            this.forests.treesSurveyed(key) ? OptionalInt.of(this.forests.rootCandidates(key)) : OptionalInt.empty(),
            tools.lacked(), tools.unread()
        );
    }

    private OptionalLong ago(final long then) {
        return then == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(this.tick.getAsLong() - then);
    }

    /**
     * Words how the passes run, for the operator.
     *
     * @param passes the values read
     * @return the two lines
     */
    static List<String> lines(final VillagerPassStatus passes) {
        final java.util.function.Function<OptionalLong, String> ago = age -> age.isEmpty() ? "never" : age.getAsLong() + " ticks ago";
        final String driven = passes.driven().entrySet().stream()
            .map(entry -> entry.getKey() + " " + entry.getValue()).collect(Collectors.joining(", "));
        return List.of(
            "runtime: a pass began " + ago.apply(passes.beganTicksAgo()) + ", last ran through " + ago.apply(passes.completedTicksAgo())
                + ", last rested or was parked " + ago.apply(passes.idleTicksAgo()) + ", " + passes.failed() + " failed since the start; activity log "
                + (passes.activityLog() ? "on" : "off") + "; " + passes.activityTally() + " (in the server log under the tag ending \".activity\").",
            "runtime: " + passes.residents() + " residents in the capture" + (passes.complete() ? "" : " (not complete)")
                + ", by phase " + passes.phases() + (passes.sleepers().isEmpty() ? "" : ", asleep by role and schedule " + passes.sleepers())
                + ", " + passes.onDuty()
                + " on duty; driven at the last pass: " + (driven.isEmpty() ? "nobody" : driven)
                + "; working " + passes.working() + ", guards patrolling " + passes.patrolling() + ", strolling "
                + passes.strolling() + ", going home or to bed " + passes.goingHome() + "."
        );
    }

    /**
     * The tools and weapons a village's residents need and do not carry.
     *
     * @param residents its residents in the capture
     * @param unread those whose wishlist could not be read
     * @param lacked how many residents need each and carry none, by the kind's name
     */
    record ToolsLacked(int residents, int unread, SortedMap<String, Integer> lacked) {
    }

    /**
     * Sums the tools and weapons a village's residents need and do not carry, from their wishlists, so an operator
     * sees a village stuck for a first tool without reading every resident.
     *
     * @param villageKey village cluster key
     * @return the sums
     */
    ToolsLacked toolsLacked(final String villageKey) {
        final SortedMap<String, Integer> lacked = new TreeMap<>();
        int residents = 0;
        int unread = 0;
        for (VillagerResidentView view : this.host.dutyCapture().residents()) {
            if (!view.villageKey().equals(villageKey)) {
                continue;
            }
            residents++;
            final Optional<List<VillagerWish>> wishes = this.wishlists.wishes(view.actorId()).value();
            unread += wishes.isEmpty() ? 1 : 0;
            wishes.orElse(List.of()).stream()
                .filter(wish -> wish.kind() == VillagerWishKind.NEED && wish.held() == 0
                    && (wish.purpose() == VillagerWishPurpose.TOOL || wish.purpose() == VillagerWishPurpose.WEAPON))
                .forEach(wish -> lacked.merge(VillagerNeedsPolicy.kindName(wish), 1, Integer::sum));
        }
        return new ToolsLacked(residents, unread, lacked);
    }

    /**
     * Words the tools a village lacks, for the operator.
     *
     * @param tools the sums
     * @return its line
     */
    static String line(final ToolsLacked tools) {
        return "  tools lacked among " + tools.residents() + " residents: " + (tools.lacked().isEmpty() ? "none" : tools.lacked().entrySet().stream()
            .map(entry -> entry.getValue() + " " + entry.getKey()).collect(Collectors.joining(", ")))
            + (tools.unread() > 0 ? " (" + tools.unread() + " wishlists not read)" : "") + ".";
    }
}
