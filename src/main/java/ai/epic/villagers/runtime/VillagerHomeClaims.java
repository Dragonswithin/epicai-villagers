package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.VillageHome;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Has every resident claim its own bed as a vanilla villager does (Core API 2.79,
 * {@code actors().setVillageHome}), so vanilla counts the place as a village: Bad Omen starts a
 * raid there and zombie sieges can come.
 *
 * <p>Each pass, at most {@link #MAX_CLAIMS_PER_PASS} residents not yet known to hold their bed
 * read their claim ({@code villageHome}); one that does not hold its own bed names it. Core keeps
 * the claim with the body, gives it up when the body dies or is removed, and claims it again after
 * a restart, so a resident needs this once per process. A refusal is tried again after
 * {@link #RETRY_TICKS}: a bed whose chunk is not loaded ({@code bed_not_loaded}), or one a vanilla
 * villager or another actor holds ({@code bed_claimed}), which Core never takes from them and
 * which is logged once per bed. Server-thread only.</p>
 */
public final class VillagerHomeClaims {
    static final int MAX_CLAIMS_PER_PASS = 8;
    static final long RETRY_TICKS = 1_200L;

    private final ActorService actors;
    private final Logger logger;
    private final Set<ActorId> holding = new HashSet<>();
    private final Map<ActorId, Long> retryTick = new HashMap<>();
    private final Set<String> loggedConflicts = new HashSet<>();

    /**
     * Creates the claims owner.
     *
     * @param actors Core actor service for the village home
     * @param logger plugin logger for a bed someone else holds
     */
    public VillagerHomeClaims(final ActorService actors, final Logger logger) {
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
    }

    /**
     * Brings every resident's bed claim in step.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @return claims Core accepted this pass
     */
    public int tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return 0;
        }
        int reads = 0;
        int claimed = 0;
        final Set<ActorId> seen = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            seen.add(actorId);
            if (this.holding.contains(actorId) || reads >= MAX_CLAIMS_PER_PASS
                || currentTick < this.retryTick.getOrDefault(actorId, Long.MIN_VALUE)) {
                continue;
            }
            reads++;
            final VillageBedOwnerKey owner = view.resident().owner();
            if (holdsOwnBed(this.actors.villageHome(actorId), owner)) {
                this.holding.add(actorId);
                continue;
            }
            final WorldPosition bed = VillagerWorldPositions.blockCenter(view.world(), owner.bedX(), owner.bedY(), owner.bedZ());
            final ApiResult<ActorId> result = this.actors.setVillageHome(VillagerOwnership.PLUGIN_KEY, actorId, Optional.of(bed));
            if (result.succeeded()) {
                this.holding.add(actorId);
                this.retryTick.remove(actorId);
                claimed++;
                continue;
            }
            this.retryTick.put(actorId, currentTick + RETRY_TICKS);
            if (result.outcome() == ApiOutcome.CONFLICT && this.loggedConflicts.add(owner.bedSlotKey())) {
                this.logger.info("Resident at bed " + owner.bedSlotKey() + " cannot claim it: " + result.code()
                    + " (held by a vanilla villager or another actor); retrying later.");
            }
        }
        this.holding.retainAll(seen);
        this.retryTick.keySet().retainAll(seen);
        return claimed;
    }

    /** Forgets every claim it knew; the claims stay with the bodies. */
    public void stop() {
        this.holding.clear();
        this.retryTick.clear();
    }

    private static boolean holdsOwnBed(final ApiResult<Optional<VillageHome>> home, final VillageBedOwnerKey owner) {
        if (!home.succeeded()) {
            return false;
        }
        return home.value().flatMap(value -> value).filter(VillageHome::held).map(VillageHome::bed)
            .filter(bed -> bed.worldId().equals(owner.worldUuid())
                && (int) Math.floor(bed.x()) == owner.bedX()
                && (int) Math.floor(bed.y()) == owner.bedY()
                && (int) Math.floor(bed.z()) == owner.bedZ())
            .isPresent();
    }
}
