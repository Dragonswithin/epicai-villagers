package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionRequestId;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.World;

/**
 * Mutable state of one farmer's work session on one patch of its village field, owned by
 * {@link VillagerFarmWorkCoordinator}.
 *
 * <p>The patch is the cells within reach of the spot the coordinator chose and reserved. A
 * session harvests the ripe cells of the patch, picks up what fell, tills its trampled cells,
 * replants its open cells, and stores surplus harvest in the village storage; Core walks the
 * farmer within reach of each cell (the world action's approach) and to each drop and chest. At
 * most one Core request is in flight at a time ({@link #pending}: a world action, pickup, bank walk, or
 * container transfer); each of them may walk the farmer on Villagers' behalf
 * ({@link #pendingFamily}), so the farmer stays driven until it ends or the session's end
 * cancels it ({@link VillagerFarmSessionRunner#release}). An admitted original remains at the head
 * of the collection queue until its own terminal result arrives. A cell Core's approach could not reach is remembered in
 * {@link #unreachable}. The deadline bounds the current stage and is pushed back while Core
 * suspends the farmer for a reflex episode. Server-thread only.</p>
 */
final class VillagerFarmSession {
    /** Where the session is in its work. */
    enum Stage {
        HARVEST,
        COLLECT,
        TILL,
        PLANT,
        DEPOSIT,
        DONE
    }

    /** The earlier attempt that spent this stack's one retry. */
    enum DropRetry { NONE, BANK_WALK, PICKUP }

    /** One physical stack from the original break. A positive deadline bounds its pre-admission
     * settling wait in server ticks. A retry may exclude the first bank, but only a prior
     * admitted pickup spends this stack's share of the per-crop pickup allowance. */
    record Drop(WorldActionRequestId harvest, WorldActionDrop stack, long settleUntilTick,
                Optional<WorldPosition> failedBank, DropRetry retry) {
        Drop(WorldActionRequestId harvest, WorldActionDrop stack) {
            this(harvest, stack, 0L, Optional.empty(), DropRetry.NONE);
        }

        boolean retried() { return retry != DropRetry.NONE; }
        boolean newPickup() { return retry != DropRetry.PICKUP; }
    }

    final ActorId actorId;
    final OwnerKey ownerKey;
    final String villageKey;
    final World world;
    final VillagerFarmCell spot;
    final List<VillagerFarmCell> reach;
    final Deque<VillagerFarmCell> harvestQueue = new ArrayDeque<>();
    final Map<VillagerFarmCell, VillagerCropKind> harvested = new LinkedHashMap<>();
    final Deque<Drop> collectQueue = new ArrayDeque<>();
    /** Dry stance of a pending bank walk or protected pickup; absent for an ordinary pickup. */
    WorldPosition pendingPickupBank;
    /** Exact original already offered a dry-bank walk. Cleared once for an alternate after failure. */
    UUID bankWalkDrop;
    /** Accepted first pickup attempts by item for the current completed crop break. */
    final Map<ItemKey, Integer> pickupsStarted = new LinkedHashMap<>();
    final Deque<VillagerFarmCell> tillQueue = new ArrayDeque<>();
    final Deque<VillagerFarmCell> plantQueue = new ArrayDeque<>();
    final Deque<Map.Entry<ItemKey, Integer>> depositQueue = new ArrayDeque<>();
    /** Cells Core's approach could not reach this session, for the coordinator's cooldown. */
    final Set<VillagerFarmCell> unreachable = new LinkedHashSet<>();
    int consecutiveUnreachable;
    /** Seeds this session asked Core to plant, for its end log. */
    int planted;
    /** Cells this session asked Core to plant. */
    final java.util.Set<VillagerFarmCell> sown = new java.util.LinkedHashSet<>();
    /** Cells whose harvest Core refused {@code player_placed}: a player planted what grows there. */
    final java.util.Set<VillagerFarmCell> playerPlaced = new java.util.LinkedHashSet<>();
    /** Field cells this session tilled again: farmland that had turned back to dirt or been trampled. */
    int tilled;
    Stage stage = Stage.HARVEST;
    UUID pending;
    /** Native family captured at submission, including when a timeout later changes the farm stage. */
    PendingFamily pendingFamily;
    enum PendingFamily { WORLD_ACTION, PICKUP, CONTAINER_TRANSFER, BANK_WALK }
    VillagerFarmCell pendingCell;
    VillagerCropKind pendingCrop;
    /** Chests already unable to take the current surplus item in this session. */
    final Set<WorldPosition> fullDepositContainers = new LinkedHashSet<>();
    /** Original native deposit until its completion and actual quantity can be reconciled. */
    ContainerTransferRequest depositRequest;
    long deadlineTick;
    /** Whether it tills bare dirt; a harvest stand-in's session tills nothing. */
    boolean tills = true;
    /**
     * Whether it harvests ripe cells and stores surplus harvest; a session of a village whose chests are at their food
     * cap does neither, and tills and sows only ("Keep sowing, leave ripe").
     */
    boolean harvests = true;
    /**
     * Whether it puts its deposit off: its farmer is at a far field with work left beyond this patch
     * ({@link VillagerFarFieldOutings}), so the walk to the chests waits for its last patch there.
     */
    boolean carriesOn;
    /** Core's code for the last request it refused, for the log; empty while none was. */
    String lastRefusal = "";

    VillagerFarmSession(
        final ActorId actorId,
        final OwnerKey ownerKey,
        final String villageKey,
        final World world,
        final VillagerFarmCell spot,
        final List<VillagerFarmCell> reach
    ) {
        this.actorId = actorId;
        this.ownerKey = ownerKey;
        this.villageKey = villageKey;
        this.world = world;
        this.spot = spot;
        this.reach = List.copyOf(reach);
    }

    void enter(final Stage next, final long currentTick, final long stageTicks) {
        this.stage = next;
        this.deadlineTick = currentTick + stageTicks;
    }

    boolean overdue(final long currentTick) {
        return currentTick >= this.deadlineTick;
    }
}
