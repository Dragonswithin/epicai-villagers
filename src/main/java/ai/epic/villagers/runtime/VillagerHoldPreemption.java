package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Makes a conversation hold stop its resident, and reports what each held resident is still
 * finishing (Villagers API 2.7, {@code VillagerEngagementStatus.pendingCode}).
 *
 * <p>Live on the test server (2026-11-09) a hold was accepted while the resident kept walking: the host
 * preempted only patrols, visits and field work, and every other owner went on with a task already
 * under way. Then, refusing such residents ({@code resident_busy}, API 2.6) left five of eight
 * residents unable to talk. Now {@link VillagerRuntimeHost} calls {@link #preempt} for every held
 * resident at the start of each pass. Each owner ends the resident's task at once by cancelling its
 * current Core request: a route, a world action, an approaching exchange, and since Core API 2.104
 * a pickup, a chest transfer, a craft or a keeper's interaction ({@link VillagerCoreCancels}). When
 * Core does not stop the request (it is already committing it), the owner lets it finish and
 * submits no further step. A held resident is in every owner's busy set, so nothing new starts for
 * it.</p>
 *
 * <p>At the end of the pass {@link #pending} names, for each held resident some owner still has,
 * the first matching code in construction order. The host hands that map to
 * {@link VillagerEngagementRegistry#settle}; a held resident absent from it is effective. The
 * engagement service reads {@link #pendingFor} when a hold begins, so the new hold's status names
 * what will keep the resident from the start, and refuses a hold {@code resident_busy} when that
 * is {@link #ON_DUTY}. The owners are passed in as functions, so this class holds no state of its
 * own and needs neither Core nor Bukkit. Server-thread only.</p>
 */
public final class VillagerHoldPreemption {
    /** Pending code while Core's reflexes have the resident (fleeing, fighting, escaping harm). */
    public static final String REFLEX = "reflex";
    /** Pending code while a raid duty holds the resident: a guard post, ladder or doorway. */
    public static final String ON_DUTY = "on_duty";

    private final List<Preempt> preempts;
    private final Map<String, Supplier<Set<ActorId>>> finishing;

    /**
     * @param preempts every owner's per-resident preempt, called in order
     * @param finishing residents each owner still has, by pending code, in the order codes are
     *     chosen; {@link #ON_DUTY} names the raid duties
     */
    public VillagerHoldPreemption(
        final List<Preempt> preempts,
        final LinkedHashMap<String, Supplier<Set<ActorId>>> finishing
    ) {
        this.preempts = List.copyOf(Objects.requireNonNull(preempts, "preempts"));
        this.finishing = new LinkedHashMap<>(Objects.requireNonNull(finishing, "finishing"));
    }

    /**
     * Asks every owner to end what each held resident is doing.
     *
     * @param held residents a hold or a resident request has
     * @param currentTick server tick
     */
    public void preempt(final Set<ActorId> held, final long currentTick) {
        for (ActorId actorId : held) {
            for (Preempt preempt : this.preempts) {
                preempt.preempt(actorId, currentTick);
            }
        }
    }

    /**
     * @param held residents with an active hold
     * @return for each one an owner still has, the first matching pending code
     */
    public Map<ActorId, String> pending(final Set<ActorId> held) {
        final Map<ActorId, String> pending = new HashMap<>();
        for (Map.Entry<String, Supplier<Set<ActorId>>> entry : this.finishing.entrySet()) {
            final Set<ActorId> owned = entry.getValue().get();
            for (ActorId actorId : held) {
                if (owned.contains(actorId)) {
                    pending.putIfAbsent(actorId, entry.getKey());
                }
            }
        }
        return Map.copyOf(pending);
    }

    /**
     * @param actorId a resident
     * @return what would keep it from stopping for a hold now, or empty when nothing would
     */
    public java.util.Optional<String> pendingFor(final ActorId actorId) {
        return java.util.Optional.ofNullable(this.pending(Set.of(actorId)).get(actorId));
    }

    /** One owner's per-resident preempt; returns true when it ended or set to end a task. */
    @FunctionalInterface
    public interface Preempt {
        /**
         * @param actorId held resident
         * @param currentTick server tick
         * @return true when a task was ended or set to end
         */
        boolean preempt(ActorId actorId, long currentTick);
    }
}
