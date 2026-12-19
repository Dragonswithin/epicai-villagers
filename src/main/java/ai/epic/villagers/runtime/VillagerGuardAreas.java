package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.capability.ActorDefence;
import ai.epic.core.api.capability.DefencePost;
import ai.epic.core.api.capability.DefendedArea;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Gives every guard its village to defend through Core's actor defence (Core API 2.72).
 *
 * <p>Each guard, on duty or not, is set to defend its village's {@link VillagerDefendedArea}
 * (anchor at the village center, radius reaching every home), the same area the threat watch
 * counts threats in. Core then keeps a guard's fight going across the whole village
 * however far its target is, where without an area it ends the fight once the target is 24 blocks
 * away, and keeps the guard inside the area (answering from the edge what its weapon reaches
 * beyond). No resident is named defended ({@code ownersActors} false), so Core never brings a
 * guard to a struck resident on its own: guards come when a villager who sees danger calls them
 * ({@link VillagerDangerCalls}; the maintainer, 2026-10-20). While its village is alarmed a guard's door or
 * roof post ({@link VillagerGuardPosts}, Core API 2.83) is sent with the area, and dropped again at
 * stand-down; this is the only writer of a guard's defence. The
 * defence is kept with the body. This sets it once per process for each guard, and again when
 * the village center or the guard's post changes; at most {@link #MAX_UPDATES_PER_PASS} Core calls a pass, and a
 * refused call is tried again on a later pass. Server-thread only.</p>
 */
public final class VillagerGuardAreas {
    static final int MAX_UPDATES_PER_PASS = 8;

    private final ActorService actors;
    private final Map<ActorId, ActorDefence> applied = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param actors Core actor service for each guard's defence
     */
    public VillagerGuardAreas(final ActorService actors) {
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
    }

    /**
     * Brings every guard's defence in step with its village and its post.
     *
     * @param capture latest resident capture
     * @param posts each guard's door post while its village is alarmed
     * @return defences Core accepted this pass
     */
    public int tick(final VillagerResidentCapture capture, final Function<ActorId, Optional<DefencePost>> posts) {
        if (!capture.complete()) {
            return 0;
        }
        int calls = 0;
        int set = 0;
        final Set<ActorId> guards = new HashSet<>();
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        for (VillagerResidentView view : capture.residents()) {
            final VillagerResidentCapture.Village village = villages.get(view.villageKey());
            if (!VillagerRolePolicyCatalog.isGuardRole(view.professionId()) || village == null) {
                continue;
            }
            guards.add(view.actorId());
            final ActorDefence wanted = defence(village.defendedArea(), posts.apply(view.actorId()));
            if (wanted.equals(this.applied.get(view.actorId())) || calls >= MAX_UPDATES_PER_PASS) {
                continue;
            }
            calls++;
            if (this.actors.setDefence(VillagerOwnership.PLUGIN_KEY, view.actorId(), wanted).succeeded()) {
                this.applied.put(view.actorId(), wanted);
                set++;
            }
        }
        this.applied.keySet().retainAll(guards);
        return set;
    }

    /** Forgets what was applied; the defences stay with the bodies. */
    public void stop() {
        this.applied.clear();
    }

    private static ActorDefence defence(final VillagerDefendedArea area, final Optional<DefencePost> post) {
        return new ActorDefence(
            Set.of(),
            false,
            Optional.of(new DefendedArea(VillagerWorldPositions.of(area.center()), area.radiusBlocks())),
            post
        );
    }
}
