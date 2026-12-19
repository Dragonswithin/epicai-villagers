package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Says which owner drives a resident while it stands outside its village's height band, so that a resident hurt or
 * killed off its level can be traced to the owner that took it there (Minds, as director, 2026-11-15: the miner Quentin
 * stood more than twelve blocks off his mountain village's height nine seconds before he died of a fall, and no line
 * said which owner had him; Core records a walk's sender only once the walk ends).
 *
 * <p>The host passes, every pass, the residents each owner drives by name ({@link #look}). A resident standing more than
 * {@link VillagerFarmSites#MAX_CLIMB} from its village centre's height gets one line on leaving the band, naming its place
 * and the first owner that drives it, or none, and one more each time that owner changes while it stays out; back inside
 * the band it is forgotten. It decides nothing and moves nobody. Memory only. Server-thread only.</p>
 */
final class VillagerOffLevelWatch {
    private final Logger logger;
    /** The owner last named for each resident outside its band. */
    private final Map<ActorId, String> said = new HashMap<>();

    /** @param logger the activity log */
    VillagerOffLevelWatch(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param capture the residents now
     * @param owners the residents each owner drives, by the owner's name, in the order they are asked
     */
    void look(final VillagerResidentCapture capture, final Map<String, Set<ActorId>> owners) {
        final Set<ActorId> seen = new java.util.HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            final Location at = view.position();
            if (at == null) {
                continue;
            }
            final double off = at.getY() - view.villageCenter().getY();
            if (Math.abs(off) <= VillagerFarmSites.MAX_CLIMB) {
                continue;
            }
            seen.add(view.actorId());
            final String owner = owners.entrySet().stream().filter(entry -> entry.getValue().contains(view.actorId()))
                .map(Map.Entry::getKey).findFirst().orElse("no owner");
            if (!owner.equals(this.said.put(view.actorId(), owner))) {
                this.logger.info(view.resident().identityName() + " stands " + (int) Math.round(Math.abs(off)) + " blocks "
                    + (off > 0 ? "above" : "below") + " its village's height (y " + view.villageCenter().getBlockY() + ", where its homes stand) at "
                    + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ() + ", driven by " + owner + ".");
            }
        }
        this.said.keySet().retainAll(seen);
    }
}
