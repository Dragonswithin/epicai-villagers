package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerVisit;
import ai.epic.villagers.api.VillagerVisitId;
import ai.epic.villagers.api.VillagerVisitState;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * One travelling trader's trip as {@link VillagerTravellingTraders} runs it: who travels between which villages,
 * what it loaded and looks for, where the trip stands ({@link Phase}), and the Core requests it follows, the road
 * ({@link VillagerTraderRoad}) and the chest trip under way.
 *
 * <p>A plain mutable record shared by the trip's owners in this package; it has no behaviour beyond {@link #inHost}
 * and {@link #visit}, the public view of the trip. What of it outlives a restart is what
 * {@code VillagerTravellingTraders} writes to the trip store; the rest is learned again. Server-thread only.</p>
 */
final class VillagerTraderTrip {
    /** Where a trip stands; stored by name. */
    enum Phase { LOADING, OUTBOUND, DELIVERING, VISITING, RETURNING, UNLOADING, ENDED }

    /** One chest trip: an item and how many of it, at a chest. */
    record Step(VillagerVillageFeatureCatalog.Feature chest, ItemKey item, int amount) {
    }

    final VillagerVisitId visitId;
    final ActorId actorId;
    final UUID identityId;
    final String home;
    final String host;
    final long startedTick;
    final boolean standIn;
    final Map<ItemKey, Integer> carried = new LinkedHashMap<>();
    final Map<ItemKey, Integer> wanted = new LinkedHashMap<>();
    final Deque<Step> queue = new ArrayDeque<>();
    /** Original keyed source terms. The head is retained until its terminal cargo update commits. */
    final Deque<ai.epic.villagers.population.VillagerTraderTripStore.LoadStep> exactLoading = new ArrayDeque<>();
    boolean exactLoadReview;
    /** The village a shut-in trader cannot leave, as its line names it; null while it is free. Not stored: learned again. */
    String shutIn;
    /** Whether the road under way just failed because it could not begin on foot. */
    boolean noWayOut;
    /** Roads asked in vain in a row while a shut-in trader stood in one place; each doubles the wait. Not stored. */
    int shutInTries;
    /** Where a shut-in trader stood when its last road failed; null while it is free. Not stored. */
    org.bukkit.Location shutInAt;
    /** Awake ticks, without a break, for which Core has known neither its actor nor its road; not stored. */
    long unknownTicks;
    /** Whether it carries relief to a village in need: a gift put into the host's chest, with nothing sold or bought. */
    boolean relief;
    /** Whether what it delivers is to be worked out again from what it carries: on arrival and after a restart. */
    boolean deliverAgain;
    /** Whether it is shut in at its host after its stay, and so the host's visitor again. */
    boolean guest;

    String name;
    boolean unnamed;
    boolean unloadAgain;
    Phase phase = Phase.LOADING;
    double distance;
    NavigationRequestId transit;
    /** Where the road under way leads, and whether Core has stopped answering for its request. */
    WorldPosition target;
    /** The kind of place the road ends at, for the arrival line; null after a restart. */
    String place;
    boolean statusMissing;
    /** Places Core could not set this trader down at, as {@code x,y,z}; not asked for again on this trip. */
    final Set<String> refusedTargets = new HashSet<>();
    /** The road request whose failed or cancelled end has been logged. */
    NavigationRequestId reportedEnd;
    /** The road request Core last read as cancelled, not yet believed: a cancel is believed only at the read after it. */
    NavigationRequestId cancelSeen;
    /** What it carried of its own before the trip, which it keeps; null for a trip stored before this was kept. */
    Map<ItemKey, Integer> before;
    /** Chest trips Core refused in a row, and when the next is asked. */
    int chestRefusals;
    int unloadFailures;
    long chestRetryTick = Long.MIN_VALUE;
    /** What it carried when it last took the road, read while it had a body. */
    InventorySnapshot roadInventory;
    int roads;
    long roadTick;
    /** The current road request was read from the saved trip instead of submitted by this scheduler. */
    boolean restoredRoad;
    long retryTick = Long.MIN_VALUE;
    UUID transfer;
    Step step;
    long transferTick;
    Long arrivedTick;
    long stayUntilTick;
    boolean overnight;
    String outcome;
    Long endedTick;

    VillagerTraderTrip(
        final VillagerVisitId visitId, final ActorId actorId, final UUID identityId, final String name, final String home,
        final String host, final long startedTick, final boolean standIn
    ) {
        this.visitId = visitId;
        this.actorId = actorId;
        this.identityId = identityId;
        this.name = name;
        this.home = home;
        this.host = host;
        this.startedTick = startedTick;
        this.standIn = standIn;
    }

    /** @return whether it is in its host village: visiting, or shut in there on its way home */
    boolean inHost() {
        return this.phase == Phase.VISITING || this.phase == Phase.DELIVERING || this.phase == Phase.RETURNING && this.guest;
    }

    /** @return the trip as consumers see it */
    VillagerVisit visit() {
        final VillagerVisitState state = switch (this.phase) {
            case LOADING, OUTBOUND -> VillagerVisitState.OUTBOUND;
            case DELIVERING, VISITING -> VillagerVisitState.VISITING;
            case RETURNING, UNLOADING -> VillagerVisitState.RETURNING;
            case ENDED -> VillagerVisitState.HOME;
        };
        final List<ExchangeLine> lines = new ArrayList<>();
        this.carried.forEach((item, amount) -> lines.add(new ExchangeLine(item, amount)));
        return new VillagerVisit(
            this.visitId, new VillagerEncounterParty(this.actorId, this.identityId), this.home, this.host, state, lines, List.copyOf(this.wanted.keySet()),
            this.startedTick, Optional.ofNullable(this.arrivedTick), Optional.ofNullable(this.endedTick),
            this.phase == Phase.ENDED ? Optional.of(this.outcome) : Optional.empty()
        );
    }
}
