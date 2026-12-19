package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.control.EntityInteractionRequest;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Builds the original animal, gate and walking requests for the server-thread stocking journal.
 * The journal owns gate actuation through its directed requests. While leading, Core walks
 * through the already-open gate without taking ownership of passage closure.
 */
final class VillagerPenStockingRequests {
    private static final NavigationConstraints LEAD_ROUTE = new NavigationConstraints(
        false, false, false, false, false, false, VillagerNavigationRequests.MAX_SAFE_DROP_BLOCKS,
        SurfaceRoutePreference.PREFER_SURFACE, false
    );
    private VillagerPenStockingRequests() { }

    static EntityInteractionRequest animal(final VillagerPenStockingStore.Session session, final boolean release) {
        return new EntityInteractionRequest(VillagerOwnership.PLUGIN_KEY,new ActorId(session.actor()),
            release ? EntityAction.RELEASE_LEAD : EntityAction.USE_HELD_ITEM,Optional.of(session.animal()));
    }

    static WorldActionRequest gate(final VillagerPenStockingStore.Session session, final VillagerAnimalPenStore.Plan pen,
        final VillagerResidentView worker, final boolean open, final Instant now) {
        final var pending=session.pending().orElseThrow();
        final var gate=pen.gates().get(pending.family()==VillagerPenStockingStore.Family.WORLD_SECOND_GATE ? 1 : 0);
        return new WorldActionRequest(new WorldActionRequestId(pending.intent()),worker.actorId(),WorldActionKind.USE_BLOCK,
            VillagerWorldPositions.blockCenter(worker.world(),gate.x(),gate.y(),gate.z()),Optional.empty(),pen.gate(),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,worker.snapshot().ownerKey(),Set.of(WorldActionKind.USE_BLOCK),
                "villagers_pen_stocking",now.plusSeconds(90)),MutationConstraints.strictSingleBlock(),true,Optional.of(open),
            Optional.empty(),Optional.empty(),Optional.empty());
    }

    /** North of the gate, on the same level as the enclosure. */
    static NavigationRequest approachGate(final VillagerPenStockingStore.Session session,
        final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker) {
        return walk(session, worker, pen.site().minX() + 3, pen.site().feetY(), pen.site().minZ() - 4);
    }

    /** Pulls beyond the entrance centerline on the side opposite the original follower. */
    static NavigationRequest alignGate(final VillagerPenStockingStore.Session session,
        final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker, final double followerX) {
        final int offset = followerX > pen.site().minX() + 3.5 ? -3 : 3;
        return walk(session, worker, pen.site().minX() + 3 + offset, pen.site().feetY(), pen.site().minZ() - 4);
    }

    static NavigationRequest enter(final VillagerPenStockingStore.Session session, final VillagerAnimalPenStore.Plan pen,
        final VillagerResidentView worker) {
        return walk(session, worker, pen.site().minX() + 3, pen.site().feetY(), pen.site().minZ() + 5);
    }

    private static NavigationRequest walk(final VillagerPenStockingStore.Session session,
        final VillagerResidentView worker, final int x, final int y, final int z) {
        return new NavigationRequest(VillagerOwnership.PLUGIN_KEY,worker.actorId(),
            VillagerWorldPositions.blockCenter(worker.world(), x, y, z),
            NavigationPriority.ROUTINE,NavigationMode.PHYSICAL,LEAD_ROUTE,
            new ArrivalEnvelope(0.25D,0.75D,true),GroundGait.WALK)
            .withSubmissionKey(new SubmissionKey("pen-stock/"+session.pending().orElseThrow().intent()));
    }
}
