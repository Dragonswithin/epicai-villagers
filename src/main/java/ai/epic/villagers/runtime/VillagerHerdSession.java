package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Mutable state of one livestock keeper's work session, owned by
 * {@link VillagerHerdWorkCoordinator}.
 *
 * <p>A shearing session shears each of its sheep in turn, gathers the wool that fell, and stores
 * it in the village storage once enough is carried. A breeding session first fetches feed from
 * the village storage when the keeper carries too little, then feeds each of its two adults. At
 * most one Core request is in flight ({@link #pending}: a container transfer, an entity
 * interaction, or a pickup). Core can walk the keeper for any request. A refusal to cancel leaves
 * that original request draining. Each egg or wool pickup retains its original item and body
 * for the native-event property check. The deadline bounds
 * the current stage and is pushed back while Core suspends the keeper for a reflex episode.
 * Server-thread only.</p>
 */
final class VillagerHerdSession {
    /** Where the session is in its work. */
    enum Stage {
        SUPPLY,
        TEND,
        COLLECT,
        DEPOSIT,
        EGG,
        DONE
    }

    enum Product { NONE, MILK, EGG }

    Product product=Product.NONE;
    ItemKey dropItem;
    UUID dropEntity;
    final ActorProviderKey body;
    final Supplier<List<VisibleEntityFact>> dropOrigins;

    /** Matches only the original Paper keeper and selected pickup. */
    boolean isLivestockPickup(final ActorProviderKey observedBody, final UUID item) {
        return this.body.equals(observedBody) && item.equals(this.dropEntity);
    }

    boolean pickupCurrent() {
        if (this.product == Product.EGG) {
            return this.productCurrent.getAsBoolean();
        }
        return this.dropOrigins.get().stream().anyMatch(fact -> fact.entityId().equals(this.dropEntity)
            && VillagerFarmProducts.availableDrop(fact, this.dropItem));
    }

    java.util.function.BooleanSupplier productCurrent=()->false;
    final ActorId actorId;
    final UUID identity;
    final java.util.function.Predicate<VillagerAnimal> admissible;
    final boolean farmer;
    int feedWithdrawal;
    final OwnerKey ownerKey;
    final String villageKey;
    /** The village centre's height, which every animal tended must stay near ({@link VillagerAnimal#withinBand}). */
    final double villageY;
    final World world;
    final Location from;
    final VillagerLivestockKind kind;
    final boolean shearing;
    final List<UUID> animals;
    final Deque<UUID> tendQueue = new ArrayDeque<>();
    final Set<ItemKey> woolSeen = new LinkedHashSet<>();
    final Deque<ItemKey> collectQueue = new ArrayDeque<>();
    final Deque<Map.Entry<ItemKey, Integer>> depositQueue = new ArrayDeque<>();
    Stage stage = Stage.TEND;
    UUID pending;
    ItemKey pendingWool;
    WorldPosition container;
    int tended;
    int pickupsOfItem;
    long deadlineTick;

    VillagerHerdSession(
        final ActorProviderKey body, final Supplier<List<VisibleEntityFact>> dropOrigins,
        final ActorId actorId,
        final UUID identity,
        final OwnerKey ownerKey,
        final String villageKey,
        final double villageY,
        final World world,
        final Location from,
        final VillagerLivestockKind kind,
        final boolean shearing,
        final List<UUID> animals,
        final java.util.function.Predicate<VillagerAnimal> admissible,
        final boolean farmer
    ) {
        this.body = body;
        this.dropOrigins = dropOrigins;
        this.actorId = actorId;
        this.identity=identity;this.admissible=admissible;this.farmer=farmer;
        this.feedWithdrawal=VillagerHerdRequests.FEED_WITHDRAWAL;
        this.ownerKey = ownerKey;
        this.villageKey = villageKey;
        this.villageY = villageY;
        this.world = world;
        this.from = from;
        this.kind = kind;
        this.shearing = shearing;
        this.animals = List.copyOf(animals);
        this.tendQueue.addAll(animals);
    }

    void enter(final Stage next, final long currentTick, final long stageTicks) {
        this.stage = next;
        this.deadlineTick = currentTick + stageTicks;
    }

    boolean overdue(final long currentTick) {
        return currentTick >= this.deadlineTick;
    }
}
