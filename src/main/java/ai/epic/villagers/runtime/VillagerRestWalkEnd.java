package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Ends every walk running on a resident when the villages begin to rest for an empty server (in
 * the question dialog: "End all walks at rest", after Firholt farmer Elena's plot walk ran unsupervised through a
 * rest on the test server, where no owner's timeout ran). {@link VillagerRuntimeHost} calls {@link #end} once, at the rest's
 * first pass ({@link VillagerEmptyServerRest#began}), where it used to end only the guards' patrols.
 *
 * <p>For each captured resident it reads Core's {@code actors().activity}. A resident is walking when Core reports
 * an active navigation request on its body. Every walking resident is handed to {@link VillagerHoldPreemption#preempt},
 * the same hand-over a conversation hold uses, so each Villagers owner ends its own walk and work and gives it again
 * once a player joins; the wake is spread out by {@link VillagerWakeStagger}. A navigation request that is still
 * running afterwards was one no owner claimed, and is cancelled through Core under the Villagers plugin key, which
 * Core refuses for another plugin's request. Left alone: a body asleep in bed, one standing in water (the call home
 * still walks swimmers to dry ground at rest, {@link VillagerCallHome#seeSwimmersThrough}), and the exempt set the host
 * supplies (travelling traders on their road, and bodies on a vehicle trip). A resident whose activity Core cannot
 * read is left alone too and counted, so a missing read never ends work blindly.</p>
 *
 * <p>Server-thread only; it keeps no state between calls.</p>
 */
final class VillagerRestWalkEnd {
    /** What one call ended. */
    record Result(int walking, int cancelled, int unread) {
    }

    private final Function<ActorId, ApiResult<ActorActivity>> activity;
    private final NavigationService navigation;
    private final Predicate<VillagerResidentView> inWater;
    private final Supplier<Set<ActorId>> exempt;
    private final BiConsumer<Set<ActorId>, Long> preempt;

    /**
     * @param activity Core's read of what runs on an actor's body
     * @param navigation Core navigation, for walks no owner claimed
     * @param inWater whether a resident stands in water now
     * @param exempt residents whose travel continues through a rest
     * @param preempt every owner's hand-over of a resident's work, as a hold takes it
     */
    VillagerRestWalkEnd(
        final Function<ActorId, ApiResult<ActorActivity>> activity,
        final NavigationService navigation,
        final Predicate<VillagerResidentView> inWater,
        final Supplier<Set<ActorId>> exempt,
        final BiConsumer<Set<ActorId>, Long> preempt
    ) {
        this.activity = Objects.requireNonNull(activity, "activity");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.inWater = Objects.requireNonNull(inWater, "inWater");
        this.exempt = Objects.requireNonNull(exempt, "exempt");
        this.preempt = Objects.requireNonNull(preempt, "preempt");
    }

    /**
     * Ends every walk running on a captured resident, apart from those left alone.
     *
     * @param capture the resident capture of the rest's first pass
     * @param currentTick server tick
     * @return how many residents were walking, how many unclaimed walks were cancelled, and how many reads failed
     */
    Result end(final VillagerResidentCapture capture, final long currentTick) {
        final Set<ActorId> exempt = this.exempt.get();
        final Set<ActorId> walking = new HashSet<>();
        int unread = 0;
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actor = view.actorId();
            if (exempt.contains(actor) || this.inWater.test(view)) {
                continue;
            }
            final ActorActivity now = this.activity.apply(actor).value().orElse(null);
            if (now == null) {
                unread++;
                continue;
            }
            if (!now.sleeping() && now.navigation().isPresent()) {
                walking.add(actor);
            }
        }
        if (walking.isEmpty()) {
            return new Result(0, 0, unread);
        }
        this.preempt.accept(Set.copyOf(walking), currentTick);
        int cancelled = 0;
        for (ActorId actor : walking) {
            final var left = this.activity.apply(actor).value().flatMap(ActorActivity::navigation);
            if (left.isPresent() && this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actor, left.orElseThrow()).succeeded()) {
                cancelled++;
            }
        }
        return new Result(walking.size(), cancelled, unread);
    }
}
