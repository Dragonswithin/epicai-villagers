package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Keeps Core's food reserve on each resident's body equal to the food it owes players, so that Core's eating reflex never
 * eats what is a player's (Minds, as director, 2026-11-15, after core-opus confirmed the reflex eats during requests too),
 * except at the hunger edge. What is owed is the ledger's ({@link VillagerObligations#foodOwed}); this only carries it to
 * the body Core knows now.
 *
 * <p>Each body's wanted reserve is compared with the one Core holds for it ({@code ActorService.foodReserve}), never with
 * a memory of what was sent, and set when they differ: for the characters a committed ledger change touched
 * ({@link #changed}), and every {@link #RESYNC_TICKS} for every resident ({@link #tick}). So the first resync after a
 * start clears a reserve Core kept across a restart that no row backs any more, the new body a park or replacement gives
 * gets its reserve, and a send Core refused is tried again (villagers-review on bede5a2, 2). A refused send is said once
 * a body until one is taken.</p>
 *
 * <p>At the hunger edge a body's reserve is dropped, so that the reflex may eat what it carries (Minds, as director,
 * 2026-11-15, from villagers-review on bede5a2, 1, and the maintainer's own the same day: "Resident may eat at the edge"; kept, the resident would starve with a
 * player's bread in its pockets and drop it with its body; dropped, it lives and the player may yet be repaid). The debt
 * stays owed: food eaten so makes it short, and {@link VillagerObligations#lapseEaten} keeps it a game day, repaid from
 * the resident's own food if it comes by some, then lapses with its warning. One line names the player's goods when a
 * reserve is dropped; it comes back once the body is above the edge. The game-day lapse also stays the fallback for food
 * eaten before a reserve reached Core. Memory holds only which lines were said. Server-thread only.</p>
 */
final class VillagerFoodReserves {
    /** How often every resident's reserve is checked against the ledger and Core's stored one, in server ticks. */
    static final long RESYNC_TICKS = 100L;

    private final VillagerObligations obligations;
    private final Set<ItemKey> foods;
    private final Supplier<Map<UUID, ActorId>> residents;
    private final Function<ActorId, Map<ItemKey, Integer>> stored;
    /** Sends a reserve to Core's actor ({@code ActorService.setFoodReserve}); true when Core took it. */
    private final BiPredicate<ActorId, Map<ItemKey, Integer>> send;
    private final Predicate<ActorId> atTheEdge;
    private final Logger logger;
    private final Set<ActorId> refusedSaid = new HashSet<>();
    private final Set<ActorId> droppedSaid = new HashSet<>();
    private long nextResyncTick;

    /**
     * @param obligations the ledger, whose committed changes this follows
     * @param foods the items that are food
     * @param residents every resident's actor now, by character identity
     * @param stored the reserve Core holds for an actor now ({@code ActorService.foodReserve})
     * @param send sends a reserve to Core; true when taken
     * @param atTheEdge whether a body is at the hunger edge, by the meal checks or its food bar
     * @param logger the activity log
     */
    VillagerFoodReserves(
        final VillagerObligations obligations,
        final Set<ItemKey> foods,
        final Supplier<Map<UUID, ActorId>> residents,
        final Function<ActorId, Map<ItemKey, Integer>> stored,
        final BiPredicate<ActorId, Map<ItemKey, Integer>> send,
        final Predicate<ActorId> atTheEdge,
        final Logger logger
    ) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
        this.foods = Set.copyOf(foods);
        this.residents = Objects.requireNonNull(residents, "residents");
        this.stored = Objects.requireNonNull(stored, "stored");
        this.send = Objects.requireNonNull(send, "send");
        this.atTheEdge = Objects.requireNonNull(atTheEdge, "atTheEdge");
        this.logger = Objects.requireNonNull(logger, "logger");
        obligations.changes(this::changed);
    }

    /** Sets the reserves of characters a committed ledger change touched. */
    void changed(final Set<UUID> identities) {
        final Map<UUID, ActorId> now = this.residents.get();
        identities.forEach(identity -> Optional.ofNullable(now.get(identity)).ifPresent(actor -> this.sync(identity, actor)));
    }

    /**
     * Every {@link #RESYNC_TICKS}, sets every resident's reserve where Core's differs from the one wanted now.
     *
     * @param currentTick server tick
     */
    void tick(final long currentTick) {
        if (currentTick < this.nextResyncTick) {
            return;
        }
        this.nextResyncTick = currentTick + RESYNC_TICKS;
        final Map<UUID, ActorId> now = this.residents.get();
        now.forEach(this::sync);
        this.refusedSaid.retainAll(now.values());
        this.droppedSaid.retainAll(now.values());
    }

    private void sync(final UUID identity, final ActorId body) {
        final Map<ItemKey, Integer> owed = this.obligations.foodOwed(identity, this.foods);
        final boolean edge = !owed.isEmpty() && this.atTheEdge.test(body);
        final Map<ItemKey, Integer> wanted = edge ? Map.of() : owed;
        if (edge && this.droppedSaid.add(body)) {
            this.logger.warning("Character " + identity + " is at the hunger edge: its reserve of a player's food is dropped so that it may"
                + " eat (" + this.obligations.foodOwedByPlayer(identity, this.foods) + "); what it eats stays owed a game day.");
        } else if (!edge) {
            this.droppedSaid.remove(body);
        }
        if (wanted.equals(this.stored.apply(body))) {
            this.refusedSaid.remove(body);
            return;
        }
        if (this.send.test(body, wanted)) {
            this.refusedSaid.remove(body);
        } else if (this.refusedSaid.add(body)) {
            this.logger.warning("Core did not take the food reserve " + wanted + " for character " + identity
                + "'s body; it is set again at the next check.");
        }
    }
}
