package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Sends one resident to stand by a bed whose replacement is due but cannot come because the bed's chunk is not
 * loaded (Minds, 2026-11-13; live, Estelle's replacement waited at a bed nobody walked near). A body keeps the
 * chunks round it loaded, so with a resident standing there the coordinator can look at the bed itself and put the
 * replacement in it on its own next pass; this owner asks nothing of it and nothing of Core beyond an ordinary walk.
 * Since Core API 3.3 the coordinator also has Core read such a bed at its village's dawn and make the body there
 * ({@code VillagerUnloadedBedReads}), so a walk matters where Core cannot read the bed from a saved chunk.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS}, for each due bed the host names ({@link Bed}) whose chunk is not loaded, the
 * bed's village is the nearest one of its world whose defended area, widened by {@link #VILLAGE_MARGIN_BLOCKS},
 * holds it. A bed more than {@link VillagerFarmSites#MAX_CLIMB} above or below its village's height gets nobody
 * (nobody is sent beyond that band). Otherwise one resident of that village is sent: awake, off
 * duty, no guard unless the village has nobody but guards left (Minds, 2026-11-13: live, 775:63:1032 had three
 * guards and an empty farmer's bed), and there a guard on duty too when the bed lies inside the defended area
 * ({@link #defendedArea}; Minds, 2026-11-14: by day the only guard awake was on duty), driven by no other owner, neither starving nor at the edge of starving, and of those the nearest
 * to the bed. One village has one such walk at a time. The walk is dry
 * ({@link VillagerNavigationRequests#DRY_VILLAGE_ROUTE}: no swimming, no block changed) and ends within three
 * blocks of the bed. Arrived, the resident stands there, in {@link #activeActorIds} so that no other owner walks it
 * off, until the bed is no longer due (its replacement has come), or {@link #STAND_TICKS} pass, or it goes off its
 * active phase, grows hungry or is gone. A walk that fails, a walk still running after {@link #WALK_TIMEOUT_TICKS}
 * and a stand that ends with the bed still due put the bed off for {@link #RETRY_TICKS}: something else then holds
 * the replacement (night, an alarm, a death place, a bed that is gone). Who was sent, why, and how it ended are
 * plain lines, and so, once a bed until somebody is sent, is that nobody could be and why each resident was not
 * ({@link #whyNobody}). The host may {@link #preempt} a walk or stand for a conversation hold. Memory only. Server-thread
 * only.</p>
 */
final class VillagerBedsideWalks {
    static final long CHECK_PERIOD_TICKS = 200L;
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    /** How long a resident stands by a bed whose replacement does not come. */
    static final long STAND_TICKS = 1_200L;
    /** How long a bed is left alone after a walk to it failed or a stand by it ended with nobody come. */
    static final long RETRY_TICKS = 6_000L;
    /** How far beyond a village's defended area one of its beds may lie. */
    static final double VILLAGE_MARGIN_BLOCKS = 32.0D;
    static final ArrivalEnvelope BEDSIDE = new ArrivalEnvelope(3.0D, 2.0D, true);

    /**
     * A bed whose replacement is due.
     *
     * @param slotKey the bed slot's key
     * @param world the bed's world
     * @param x bed block x
     * @param y bed block y
     * @param z bed block z
     * @param role the role the replacement takes, for the line
     * @param chunkLoaded whether the bed's chunk is loaded now
     */
    record Bed(String slotKey, UUID world, int x, int y, int z, String role, boolean chunkLoaded) {
        Bed {
            Objects.requireNonNull(slotKey, "slotKey");
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(role, "role");
        }
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final Supplier<List<Bed>> due;
    private final Consumer<ActorId> release;
    private final Logger logger;
    private final Logger plain;
    /** Each village's one walk or stand, by village key. */
    private final Map<String, Watch> watches = new HashMap<>();
    private final Map<String, Long> bedRestsUntil = new HashMap<>();
    /** Beds for which "nobody is sent" was said, until somebody is. */
    private final Set<String> nobodySaid = new java.util.HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation
     * @param walks walk ends learned from Core events
     * @param due the beds whose replacement is due now, loaded or not
     * @param release ends a chosen resident's stroll or daily walk before it is sent
     * @param logger the residents' activity log
     */
    /** A village's defended radius, inside which a guard on duty of a village of guards only may stand by a bed. */
    private java.util.function.ToDoubleFunction<VillagerResidentCapture.Village> defendedRadius = village -> -1.0D;

    VillagerBedsideWalks(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final Supplier<List<Bed>> due,
        final Consumer<ActorId> release,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.due = Objects.requireNonNull(due, "due");
        this.release = Objects.requireNonNull(release, "release");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.plain = VillagerActivityLogger.plain(logger);
    }

    /**
     * @param defendedRadius a village's defended radius in blocks, inside which a guard on duty of a village of guards only
     *     may stand by a bed; none by default
     */
    void defendedArea(final java.util.function.ToDoubleFunction<VillagerResidentCapture.Village> defendedRadius) {
        this.defendedRadius = Objects.requireNonNull(defendedRadius, "defendedRadius");
    }

    /** Reads due debt and its current chunk state on the Paper server thread without loading it. */
    static List<Bed> dueBeds(List<VillagerReplacementDebt> debts, long now, Function<UUID, World> worlds) {
        return debts.stream().filter(debt -> now >= debt.eligibleAtMillis()).map(debt -> {
            var owner = debt.owner();
            var world = worlds.apply(owner.worldUuid());
            boolean loaded = world == null || world.isChunkLoaded(owner.bedX() >> 4, owner.bedZ() >> 4);
            return new Bed(debt.bedSlotKey(), owner.worldUuid(), owner.bedX(), owner.bedY(), owner.bedZ(),
                owner.professionId().replace('_', ' '), loaded);
        }).toList();
    }

    /**
     * Follows each walk and stand and, once a check is due, sends a resident to each village's first waiting bed.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param hungry residents starving or at the edge of starving
     * @param busy residents another owner drives now
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> hungry, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        final List<Bed> beds = this.due.get();
        for (Map.Entry<String, Watch> entry : Map.copyOf(this.watches).entrySet()) {
            this.follow(entry.getKey(), entry.getValue(), beds, capture, hungry, currentTick);
        }
        this.bedRestsUntil.values().removeIf(until -> until <= currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (Bed bed : beds) {
            if (bed.chunkLoaded() || this.bedRestsUntil.containsKey(bed.slotKey())) {
                continue;
            }
            final Optional<VillagerResidentCapture.Village> village = village(bed, capture);
            if (village.isEmpty() || this.watches.containsKey(village.orElseThrow().key())) {
                continue;
            }
            this.send(bed, village.orElseThrow(), capture, hungry, busy, currentTick);
        }
    }

    private void follow(
        final String villageKey,
        final Watch watch,
        final List<Bed> beds,
        final VillagerResidentCapture capture,
        final Set<ActorId> hungry,
        final long currentTick
    ) {
        final boolean stillDue = beds.stream().anyMatch(bed -> bed.slotKey().equals(watch.bed().slotKey()));
        final Optional<VillagerResidentView> view = capture.residents().stream().filter(found -> found.actorId().equals(watch.actorId())).findFirst();
        final String unfit = view.isEmpty() ? "it is gone" : view.orElseThrow().phase() != VillagerDailyPhase.ACTIVE ? "its day is over"
            : hungry.contains(watch.actorId()) ? "it is hungry" : null;
        if (watch.request() != null) {
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walks.outcome(watch.request());
            final boolean timedOut = outcome.isEmpty() && currentTick >= watch.sinceTick() + WALK_TIMEOUT_TICKS;
            if (outcome.isEmpty() && !timedOut && stillDue && unfit == null) {
                return;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, watch.actorId(), watch.request());
            }
            this.walks.forget(watch.request());
            if (!stillDue) {
                this.end(villageKey, watch, currentTick, false, "the replacement has come, or is no longer due, before " + watch.who() + " got there");
            } else if (unfit != null) {
                this.end(villageKey, watch, currentTick, false, watch.who() + "'s walk there is ended, since " + unfit);
            } else if (outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false)) {
                this.watches.put(villageKey, new Watch(watch.actorId(), watch.who(), watch.bed(), null, currentTick));
                this.plain.info(watch.who() + " stands by the bed at " + at(watch.bed()) + ", so that it is seen and its " + watch.bed().role()
                    + " can come.");
            } else {
                this.end(villageKey, watch, currentTick, true, watch.who() + " did not get there: "
                    + outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out") + " (request " + watch.request().value() + ")");
            }
            return;
        }
        if (!stillDue) {
            this.end(villageKey, watch, currentTick, false, "its " + watch.bed().role() + " has come, or is no longer due, and " + watch.who() + " is free again");
        } else if (unfit != null) {
            this.end(villageKey, watch, currentTick, false, watch.who() + " leaves it, since " + unfit);
        } else if (currentTick >= watch.sinceTick() + STAND_TICKS) {
            this.end(villageKey, watch, currentTick, true, watch.who() + " stood by it " + STAND_TICKS + " ticks and nobody came, so something else holds the "
                + watch.bed().role() + " back");
        }
    }

    private void end(final String villageKey, final Watch watch, final long currentTick, final boolean rest, final String why) {
        this.watches.remove(villageKey);
        if (rest) {
            this.bedRestsUntil.put(watch.bed().slotKey(), currentTick + RETRY_TICKS);
        }
        this.plain.info("The bed at " + at(watch.bed()) + " of village " + villageKey + ": " + why
            + (rest ? "; it is left for " + RETRY_TICKS + " ticks." : "."));
    }

    private void send(
        final Bed bed,
        final VillagerResidentCapture.Village village,
        final VillagerResidentCapture capture,
        final Set<ActorId> hungry,
        final Set<ActorId> busy,
        final long currentTick
    ) {
        final int villageY = village.center().getBlockY();
        if (Math.abs(bed.y() - villageY) > VillagerFarmSites.MAX_CLIMB) {
            this.bedRestsUntil.put(bed.slotKey(), currentTick + RETRY_TICKS);
            this.plain.info("The bed at " + at(bed) + " of village " + village.key() + " waits unseen for its " + bed.role() + ": it lies "
                + Math.abs(bed.y() - villageY) + " blocks " + (bed.y() > villageY ? "above" : "below") + " the village's height, more than the "
                + VillagerFarmSites.MAX_CLIMB + " anybody is sent.");
            return;
        }
        // A village with nobody but guards left sends a guard: a replacement is worth more than nobody walking. One on duty
        // too where the bed lies inside the defended area, which it stands guard over anyway (Minds, 2026-11-14, as director:
        // at 775 the only guard awake by day was on duty, so nobody was ever sent).
        final boolean onlyGuards = capture.residents().stream().filter(view -> view.villageKey().equals(village.key()))
            .allMatch(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId()));
        final boolean defended = Math.hypot(bed.x() + 0.5D - village.center().getX(), bed.z() + 0.5D - village.center().getZ())
            <= this.defendedRadius.applyAsDouble(village);
        final Optional<VillagerResidentView> chosen = capture.residents().stream()
            .filter(view -> view.villageKey().equals(village.key()) && view.position() != null && view.phase() == VillagerDailyPhase.ACTIVE
                && (!view.onDuty() || onlyGuards && defended) && (onlyGuards || !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                && !busy.contains(view.actorId()) && !hungry.contains(view.actorId()))
            .min(Comparator.comparingDouble((VillagerResidentView view) -> distanceSquared(view.position(), bed))
                .thenComparing(view -> view.actorId().toString()));
        if (chosen.isEmpty()) {
            // Nobody free now: asked again at the next check, and said once a bed, with why each resident is not sent.
            if (this.nobodySaid.add(bed.slotKey())) {
                this.plain.info("Nobody is sent to stand by the bed at " + at(bed) + " of village " + village.key() + ", whose " + bed.role()
                    + " is due but whose ground is not loaded: " + whyNobody(village.key(), capture, onlyGuards, hungry, busy) + ".");
            }
            return;
        }
        this.nobodySaid.remove(bed.slotKey());
        final VillagerResidentView view = chosen.orElseThrow();
        final String who = view.resident().identityName();
        this.release.accept(view.actorId());
        final Location target = new Location(view.world(), bed.x() + 0.5D, bed.y(), bed.z() + 0.5D);
        final NavigationRequest visit = VillagerNavigationRequests.visit(view.actorId(), target, NavigationPriority.ROUTINE);
        final NavigationRequest request = new NavigationRequest(visit.submitter(), visit.actorId(), visit.target(), visit.priority(),
            visit.mode(), visit.constraints(), BEDSIDE, visit.groundGait());
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            this.bedRestsUntil.put(bed.slotKey(), currentTick + CHECK_PERIOD_TICKS * 3);
            this.plain.info(who + " was to stand by the bed at " + at(bed) + " of village " + village.key() + ", whose " + bed.role()
                + " is due but whose ground is not loaded; the walk was refused: " + submitted.code() + ".");
            return;
        }
        final NavigationRequestId id = submitted.value().orElseThrow();
        this.walks.watch(id);
        this.watches.put(village.key(), new Watch(view.actorId(), who, bed, id, currentTick));
        this.plain.info(who + " walks to stand by the bed at " + at(bed) + " of village " + village.key() + ": its " + bed.role()
            + " is due, but nobody is near enough for the bed to be seen, and no replacement comes to a bed unseen (request " + id.value() + ").");
    }

    /**
     * Why no resident of a village is sent to a bed, counted by the first reason each one fails, such as {@code 3 residents:
     * 1 not awake, 2 on duty}.
     */
    static String whyNobody(
        final String villageKey, final VillagerResidentCapture capture, final boolean onlyGuards, final Set<ActorId> hungry,
        final Set<ActorId> busy
    ) {
        final Map<String, Integer> reasons = new java.util.LinkedHashMap<>();
        int residents = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (!view.villageKey().equals(villageKey)) {
                continue;
            }
            residents++;
            final String reason = view.position() == null ? "without a body" : view.phase() != VillagerDailyPhase.ACTIVE ? "not awake"
                : view.onDuty() ? "on duty" : !onlyGuards && VillagerRolePolicyCatalog.isGuardRole(view.professionId()) ? "kept back as guard"
                : hungry.contains(view.actorId()) ? "starving or at the edge" : busy.contains(view.actorId()) ? "driven by another owner" : null;
            if (reason != null) {
                reasons.merge(reason, 1, Integer::sum);
            }
        }
        if (residents == 0) {
            return "the village has no resident";
        }
        final java.util.List<String> parts = new java.util.ArrayList<>();
        reasons.forEach((reason, count) -> parts.add(count + " " + reason));
        return residents + (residents == 1 ? " resident: " : " residents: ") + String.join(", ", parts);
    }

    /** The nearest village of the bed's world whose defended area, widened, holds the bed. */
    private static Optional<VillagerResidentCapture.Village> village(final Bed bed, final VillagerResidentCapture capture) {
        return capture.villages().values().stream()
            .filter(village -> village.world().getUID().equals(bed.world())
                && Math.hypot(bed.x() - village.center().getX(), bed.z() - village.center().getZ())
                    <= village.defendedArea().radiusBlocks() + VILLAGE_MARGIN_BLOCKS)
            .min(Comparator.comparingDouble((VillagerResidentCapture.Village village) ->
                    Math.hypot(bed.x() - village.center().getX(), bed.z() - village.center().getZ()))
                .thenComparing(VillagerResidentCapture.Village::key));
    }

    private static double distanceSquared(final Location from, final Bed bed) {
        final double dx = from.getX() - bed.x();
        final double dz = from.getZ() - bed.z();
        return dx * dx + dz * dz;
    }

    private static String at(final Bed bed) {
        return bed.x() + "," + bed.y() + "," + bed.z();
    }

    /** Whether the original resident has arrived and still holds this exact bed slot. */
    boolean standingBy(ActorId actor, String bedSlot) {
        return this.watches.values().stream().anyMatch(watch -> watch.actorId().equals(actor)
            && watch.bed().slotKey().equals(bedSlot) && watch.request() == null);
    }

    /** @return residents walking to a bed or standing by one, whom no other owner is to walk */
    Set<ActorId> activeActorIds() {
        return this.watches.values().stream().map(Watch::actorId).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a resident's walk or stand because a conversation hold has it now; the bed is asked for again at the next
     * check.
     *
     * @return true when a walk or stand was ended
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        final Optional<Map.Entry<String, Watch>> found = this.watches.entrySet().stream()
            .filter(entry -> entry.getValue().actorId().equals(actorId)).findFirst();
        if (found.isEmpty()) {
            return false;
        }
        final Watch watch = found.orElseThrow().getValue();
        if (watch.request() != null) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, watch.request());
            this.walks.forget(watch.request());
        }
        this.watches.remove(found.orElseThrow().getKey());
        this.logger.info(watch.who() + "'s stand by the bed at " + at(watch.bed()) + " is cut short: another owner has it.");
        return true;
    }

    /** Forgets every walk, stand and rest; a walk already submitted finishes in Core. */
    void stop() {
        this.watches.values().stream().filter(watch -> watch.request() != null).forEach(watch -> this.walks.forget(watch.request()));
        this.watches.clear();
        this.bedRestsUntil.clear();
        this.nobodySaid.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** One village's walk (request set) or stand (request null): who, the bed, and when the walk or the stand began. */
    private record Watch(ActorId actorId, String who, Bed bed, NavigationRequestId request, long sinceTick) {
    }
}
