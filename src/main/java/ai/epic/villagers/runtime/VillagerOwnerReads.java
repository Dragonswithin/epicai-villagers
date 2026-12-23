package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.population.VillagerResident;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Gives the AI tools what the running behaviours know, from the owners the operator's commands read:
 * {@link VillagerPlanReport} for the passes and a village's work, the views behind the resident service for a resident's
 * activity, recorded intentions and wishlist, {@link VillagerObligationReads} for its pockets, {@link VillagerResidentWaits}
 * for why it waits, and the host's own busy map for the task that has it. It joins and decides nothing, and keeps nothing
 * between calls. Server-thread only.
 */
final class VillagerOwnerReads implements VillagerRuntimeReads {
    private final VillagerOperatorLevers.Host host;
    private final VillagerPlanReport plan;
    private final VillagerVillageAlert alert;
    private final VillagerActivityReporter activity;
    private final VillagerPolicyActivities intentions;
    private final VillagerWishlists wishlists;
    private final VillagerObligationReads pockets;
    private final VillagerMealBreaks upkeep;
    private final VillagerResidentWaits waits;
    private final BooleanSupplier resting;
    private final Predicate<UUID> relocating;
    private final LongSupplier tick;

    /**
     * @param host the host's captures and busy sets
     * @param plan how the villages run and what each has to do
     * @param alert the villages' alarms
     * @param activity each resident's present activity
     * @param intentions what the last full pass planned for each resident
     * @param wishlists residents' wishlists
     * @param pockets the unfiltered read of what a resident carries, and what of it is set aside
     * @param upkeep the meal breaks, for a resident's food bar
     * @param waits why a resident waits
     * @param resting whether the villages rest because no player is online
     * @param relocating whether a character is on the road from a forgotten village to another
     * @param tick the server tick now
     */
    VillagerOwnerReads(
        final VillagerOperatorLevers.Host host,
        final VillagerPlanReport plan,
        final VillagerVillageAlert alert,
        final VillagerActivityReporter activity,
        final VillagerPolicyActivities intentions,
        final VillagerWishlists wishlists,
        final VillagerObligationReads pockets,
        final VillagerMealBreaks upkeep,
        final VillagerResidentWaits waits,
        final BooleanSupplier resting,
        final Predicate<UUID> relocating,
        final LongSupplier tick
    ) {
        this.host = Objects.requireNonNull(host, "host");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.alert = Objects.requireNonNull(alert, "alert");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.intentions = Objects.requireNonNull(intentions, "intentions");
        this.wishlists = Objects.requireNonNull(wishlists, "wishlists");
        this.pockets = Objects.requireNonNull(pockets, "pockets");
        this.upkeep = Objects.requireNonNull(upkeep, "upkeep");
        this.waits = Objects.requireNonNull(waits, "waits");
        this.resting = Objects.requireNonNull(resting, "resting");
        this.relocating = Objects.requireNonNull(relocating, "relocating");
        this.tick = Objects.requireNonNull(tick, "tick");
    }

    @Override
    public VillagerPassStatus passes() {
        return this.plan.passes();
    }

    @Override
    public boolean resting() {
        return this.resting.getAsBoolean();
    }

    @Override
    public boolean relocating(final UUID identityId) {
        return this.relocating.test(identityId);
    }

    @Override
    public Map<String, Sight> villages() {
        final long now = this.tick.getAsLong();
        return sights(this.host.dutyCapture(), key -> this.alert.alarm(key, now));
    }

    /**
     * Counts who is up in every village of a capture.
     *
     * @param capture the resident capture
     * @param alarms a village's alarm by key
     * @return the villages by key, in key order
     */
    static Map<String, Sight> sights(
        final VillagerResidentCapture capture, final java.util.function.Function<String, Optional<VillagerVillageAlert.Alarm>> alarms
    ) {
        final Map<String, Sight> seen = new java.util.TreeMap<>();
        capture.villages().keySet().forEach(key -> {
            final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
            seen.put(key, new Sight(residents.size(),
                (int) residents.stream().filter(view -> view.phase() == VillagerDailyPhase.ACTIVE).count(), alarms.apply(key)));
        });
        return seen;
    }

    @Override
    public Optional<VillageWork> village(final String villageKey) {
        return Optional.ofNullable(this.host.dutyCapture().villages().get(villageKey)).map(this.plan::work);
    }

    @Override
    public Map<ActorId, Doing> doing(final Collection<ActorId> residents) {
        final Map<ActorId, String> driven = this.host.busyForEncounters();
        final Map<ActorId, Doing> doing = new LinkedHashMap<>();
        residents.forEach(actorId ->
            doing.put(actorId, new Doing(this.activity.activity(actorId), Optional.ofNullable(driven.get(actorId)))));
        return doing;
    }

    @Override
    public ResidentState resident(final VillagerResident resident) {
        final ActorId actorId = resident.actorId();
        final Doing doing = this.doing(List.of(actorId)).get(actorId);
        final ApiResult<List<VillagerWish>> wishes = this.wishlists.wishes(actorId);
        return new ResidentState(
            doing, this.intentions.read(actorId), wishes,
            this.pockets.body(actorId), this.pockets.setAside(actorId), this.upkeep.foodLevel(actorId),
            this.waits.of(resident, this.host.dutyCapture().byActor(actorId), doing.activity(), wishes.value().orElse(List.of()))
        );
    }
}
