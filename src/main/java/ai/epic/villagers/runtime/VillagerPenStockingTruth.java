package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.control.EntityLeashSnapshot;

/** Interprets public current native evidence without inferring a leash, an item or a new character. */
final class VillagerPenStockingTruth {
    enum Attachment { OURS, FOREIGN, NONE, PENDING, UNKNOWN, STALE_CHARACTER }
    private VillagerPenStockingTruth() { }

    static Attachment attachment(final VillagerPenStockingStore.Session session, final VillagerResidentView current,
        final ApiResult<EntityLeashSnapshot> read) {
        if (current==null || !current.actorId().value().equals(session.actor())
            || !current.resident().identityId().equals(session.identity())) { return Attachment.STALE_CHARACTER; }
        if (!current.snapshot().bindingAvailable() || !current.world().getUID().equals(session.world()) || read.value().isEmpty()) {
            return Attachment.UNKNOWN;
        }
        final var actual=read.value().orElseThrow();
        if (!actual.target().equals(session.animal()) || !actual.position().worldId().equals(session.world())) { return Attachment.UNKNOWN; }
        return switch (actual.state()) {
            case PENDING -> Attachment.PENDING;
            case UNLEASHED -> Attachment.NONE;
            case ATTACHED -> current.snapshot().providerKey().equals(ActorProviderKey.paperMannequin(actual.holder().orElseThrow()))
                ? Attachment.OURS : Attachment.FOREIGN;
        };
    }

    /** A center well inside the real five-by-five interior, never the gate cell or an old target. */
    static boolean inside(final VillagerAnimalPenStore.Plan plan, final ai.epic.core.api.WorldPosition at) {
        if (!at.worldId().equals(plan.world())) { return false; }
        return at.x()>=plan.site().minX()+1.5D && at.x()<=plan.site().minX()+5.5D
            && at.z()>=plan.site().minZ()+1.5D && at.z()<=plan.site().minZ()+5.5D
            && at.y()>=plan.site().feetY()-0.25D && at.y()<=plan.site().feetY()+1.25D;
    }
}
