package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * The residents at work that another Villagers owner may take from it, as {@link VillagerRuntimeHost}
 * reads them each pass for the owners that outrank routine work: a neighbour's trade
 * ({@link VillagerNeighbourTrades}) and a repair ({@link VillagerRepairs}).
 *
 * <p>A resident in {@link #interruptible} is held only by work the taking owner may cut short (the
 * host has already left out anyone some other owner has), and {@link #leave} ends that work as a
 * conversation hold does: cut short, claims released, nothing counted against the plot, tree or
 * plant; a step Core is committing in that tick finishes first. The taker calls {@code leave} and
 * submits its own Core work on a later pass, since the cut-short request may still be stopping.
 * Immutable.</p>
 *
 * @param interruptible workers the owner may take from their work now
 * @param uninterruptible workers of the same kinds it may not: collecting drops, on a chest trip, or
 *     finishing a step for an ended session
 * @param leave ends a worker's work, given the actor and the server tick
 */
public record VillagerInterruptibleWork(Set<ActorId> interruptible, Set<ActorId> uninterruptible, BiConsumer<ActorId, Long> leave) {
    /** Nobody at work, for callers without work coordinators. */
    public static final VillagerInterruptibleWork NONE = new VillagerInterruptibleWork(Set.of(), Set.of(), (actorId, tick) -> { });

    /** Copies the sets. */
    public VillagerInterruptibleWork {
        interruptible = Set.copyOf(interruptible);
        uninterruptible = Set.copyOf(uninterruptible);
        Objects.requireNonNull(leave, "leave");
    }
}
