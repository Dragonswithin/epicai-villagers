package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Location;

/**
 * Keeps a resident where a player's {@code GO_TO} or, since API 3.2, {@code LEAD} request took it (Villagers API 2.12; live
 * 2026-11-11 on the test server: a resident asked to go home and wait arrived, was released within two
 * seconds and walked back out to its work, so the player who followed found nobody).
 *
 * <p>{@link #onRequestEnded} hears every request's end from {@link VillagerRequestRegistry} and
 * remembers a {@code GO_TO} that ended {@code COMPLETED} (arrived, or counted as arrived). On the
 * host's next step of the same pass, {@link #tick} puts a conversation hold on the resident that
 * Villagers itself holds ({@link VillagerOwnership#PLUGIN_KEY}, reason {@link #REASON}, no focus)
 * for {@link #WAIT_TICKS}, so every other owner leaves it standing there. Once the asking player
 * stands within {@link #NEAR_BLOCKS} in its world, the hold is renewed once with the player as
 * focus, so {@link VillagerEngagementFacing} turns the resident to the player, to end
 * {@link #NEAR_TICKS} later. The wait is released at once when the resident is inside a Core
 * reflex, its village is alarmed, it is on duty, its active day is over, it is no longer observed,
 * or the player is offline; the resident is not walked back afterwards. Any plugin's hold and any
 * accepted request replace a Villagers hold ({@link VillagerEngagementRegistry#engage},
 * {@link VillagerResidentRequests#submit}), which this class notices by the hold's identity and
 * forgets. Waits live in memory. Server-thread only.</p>
 */
public final class VillagerGoalWaits {
    /** Reason code of a wait's hold, read by consumers through the resident's activity. */
    public static final String REASON = "awaiting_player";
    /** How long a resident waits at its goal for the player, in ticks (two minutes). */
    public static final int WAIT_TICKS = 2_400;
    /** How near the asking player must come for the resident to turn to it, in blocks. */
    public static final double NEAR_BLOCKS = 6.0D;
    /** How long the wait lasts once the player is near, in ticks. */
    public static final int NEAR_TICKS = 400;

    private final VillagerEngagementRegistry engagements;
    private final Function<UUID, Optional<Location>> players;
    private final Map<ActorId, UUID> arrived = new LinkedHashMap<>();
    private final Map<ActorId, Wait> waits = new HashMap<>();

    /**
     * Creates the waits.
     *
     * @param engagements conversation holds
     * @param players an online player's location by UUID
     */
    public VillagerGoalWaits(final VillagerEngagementRegistry engagements, final Function<UUID, Optional<Location>> players) {
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.players = Objects.requireNonNull(players, "players");
    }

    /**
     * Remembers a go-to that arrived, and forgets a remembered one its resident's next request ends.
     *
     * @param status a request's terminal status
     */
    public void onRequestEnded(final VillagerRequestStatus status) {
        if ((status.kind() == VillagerRequestKind.GO_TO || status.kind() == VillagerRequestKind.LEAD)
            && status.state() == VillagerRequestState.COMPLETED) {
            this.arrived.put(status.actorId(), status.playerId());
        } else {
            this.arrived.remove(status.actorId());
        }
    }

    /**
     * Starts a wait for each go-to that arrived since the last pass, and turns, keeps or releases
     * the waits under way.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param alarmedVillages villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param requested residents a live request drives
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmedVillages,
        final Set<ActorId> reflexing,
        final Set<ActorId> requested
    ) {
        for (Map.Entry<ActorId, UUID> entry : this.arrived.entrySet()) {
            final VillagerResidentView view = capture.byActor(entry.getKey()).orElse(null);
            final boolean held = this.engagements.activeFor(entry.getKey())
                .filter(hold -> !hold.holder().equals(VillagerOwnership.PLUGIN_KEY)).isPresent();
            if (held || requested.contains(entry.getKey()) || !this.mayWait(view, entry.getValue(), alarmedVillages, reflexing)) {
                continue;
            }
            this.engagements.engage(new VillagerEngagementRequest(
                VillagerOwnership.PLUGIN_KEY, entry.getKey(), REASON, WAIT_TICKS, Optional.empty()
            ), currentTick).ifPresent(hold -> this.waits.put(entry.getKey(), new Wait(hold.engagementId(), entry.getValue(), false)));
        }
        this.arrived.clear();
        for (Map.Entry<ActorId, Wait> entry : Map.copyOf(this.waits).entrySet()) {
            final Wait wait = entry.getValue();
            final Optional<VillagerEngagementStatus> hold = this.engagements.activeFor(entry.getKey())
                .filter(active -> active.engagementId().equals(wait.engagementId()) && active.reasonCode().equals(REASON));
            if (hold.isEmpty()) {
                this.waits.remove(entry.getKey());
                continue;
            }
            final VillagerResidentView view = capture.byActor(entry.getKey()).orElse(null);
            if (!this.mayWait(view, wait.playerId(), alarmedVillages, reflexing)) {
                this.engagements.end(wait.engagementId(), VillagerEngagementState.RELEASED);
                this.waits.remove(entry.getKey());
                continue;
            }
            final Location player = this.players.apply(wait.playerId()).orElseThrow();
            if (!wait.near() && view.position() != null && view.world().equals(player.getWorld())
                && player.distanceSquared(view.position()) <= NEAR_BLOCKS * NEAR_BLOCKS) {
                this.engagements.engage(new VillagerEngagementRequest(
                    VillagerOwnership.PLUGIN_KEY, entry.getKey(), REASON, NEAR_TICKS, Optional.of(wait.playerId())
                ), currentTick);
                this.waits.put(entry.getKey(), new Wait(wait.engagementId(), wait.playerId(), true));
            }
        }
    }

    /** Forgets every wait; the holds themselves are cleared with the registry on a park or stop. */
    public void clear() {
        this.arrived.clear();
        this.waits.clear();
    }

    private boolean mayWait(
        final VillagerResidentView view,
        final UUID playerId,
        final Set<String> alarmedVillages,
        final Set<ActorId> reflexing
    ) {
        return view != null && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
            && !reflexing.contains(view.actorId()) && !alarmedVillages.contains(view.villageKey())
            && this.players.apply(playerId).isPresent();
    }

    private record Wait(VillagerEngagementId engagementId, UUID playerId, boolean near) {
    }
}
