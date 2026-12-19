package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementLeaving;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Ends a consumer's talk with a resident when Villagers has a reason of its own, always with an end notice on the hold
 * ({@link VillagerEngagementRegistry#leave}), so the consumer can have the resident take its leave in its own words (the maintainer,
 * 2026-11-15: "a natural finish from the NPC even if it's just a simple I need to get to work or it's late I need to
 * run"). The fourth reason, the talk's bound reached, is the registry's own ({@link VillagerEngagementRegistry#TALK_TIME_UP}).
 *
 * <p>Each pass, for each hold another plugin has, with no notice yet:</p>
 * <ul>
 * <li>the original resident begins an actual Core threat flight: its external hold ends at the event tick;</li>
 * <li>its resident's village alarmed: {@link #VILLAGE_ALARMED}, ended at once, the notice on the ended status;</li>
 * <li>its resident due to sleep, guests without a bed included: {@link #DAY_OVER}, ended after
 *     its grace ({@link VillagerEngagementRegistry#graceTicks});</li>
 * <li>a neighbour at the edge of starving (the maintainer, the same day: "Only for a starving neighbour, saying so"):
 *     {@link VillagerEngagementLeaving#FEEDS_NEIGHBOUR}, the neighbour by its own name, after the grace. A neighbour is one
 *     when it is at the edge ({@link VillagerMealBreaks#atTheEdgeActorIds}: starving with no food carried and its food bar
 *     down to {@link VillagerMealBreaks#EDGE_FOOD_LEVEL}, until it is above {@link VillagerMealBreaks#STARVING_FOOD_LEVEL}),
 *     carries no food now, and no awake resident of its village that the hand-overs would take as a giver (not in the
 *     busy set {@code VillagerGifts} is given, nor held) carries food to spare for it
 *     ({@link VillagerNeedsPolicy#spare}); then the nearest resident of its village in such a talk that has is the one.
 *     The hand-over itself is {@code VillagerGifts}'s, as for any free giver. A stock-up wish or ordinary hunger never
 *     ends a talk.</li>
 * </ul>
 * <p>One notice per talk; Villagers' own holds (greetings, encounters, waits, a trader's trip) get none. Each notice is
 * logged. Reads Core inventory snapshots; server-thread only.</p>
 */
final class VillagerTalkEndings {
    /** The resident is due to sleep, by day for a night guard too. */
    static final String DAY_OVER = "day_over";
    /** Its village is alarmed: the talk ends at once. */
    static final String THREAT_FLIGHT = "threat_flight";
    static final String VILLAGE_ALARMED = "village_alarmed";

    private final VillagerEngagementRegistry engagements;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Logger logger;

    /**
     * @param engagements the conversation holds
     * @param carried what a resident carries, from Core
     * @param logger where each notice is said
     */
    VillagerTalkEndings(
        final VillagerEngagementRegistry engagements, final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Logger logger
    ) {
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param currentTick server tick
     * @param capture the residents now
     * @param alarmed villages whose alarm is up
     * @param atTheEdge residents at the edge of starving
     * @param held residents a free giver is not: those the hand-overs held busy last pass ({@code VillagerGifts}' own busy
     *     set), and those a hold or a request has
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> atTheEdge,
        final Set<ActorId> held) {
        for (VillagerResidentView view : capture.residents()) {
            final Optional<VillagerEngagementStatus> talk = this.talk(view.actorId());
            if (talk.isEmpty()) {
                continue;
            }
            if (alarmed.contains(view.villageKey())) {
                this.notice(view, talk.orElseThrow(), VILLAGE_ALARMED, "", currentTick, 0L, "its village is alarmed");
                this.engagements.end(talk.orElseThrow().engagementId(), VillagerEngagementState.RELEASED);
            } else if (view.phase() == VillagerDailyPhase.SLEEPING) {
                this.notice(view, talk.orElseThrow(), DAY_OVER, "", currentTick, this.engagements.graceTicks(), "it is time to sleep");
            }
        }
        if (!atTheEdge.isEmpty()) {
            this.feedTheStarving(currentTick, capture, atTheEdge, held);
        }
    }

    private void feedTheStarving(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> atTheEdge,
        final Set<ActorId> held) {
        final Set<ActorId> called = new HashSet<>();
        for (VillagerResidentView starving : capture.residents()) {
            if (!atTheEdge.contains(starving.actorId()) || carriesFood(this.carried.apply(starving.actorId()))
                || starving.position() == null) {
                continue;
            }
            final boolean freeGiver = capture.residents().stream()
                .anyMatch(other -> !other.actorId().equals(starving.actorId()) && other.villageKey().equals(starving.villageKey())
                    && other.phase() == VillagerDailyPhase.ACTIVE && !held.contains(other.actorId())
                    && !atTheEdge.contains(other.actorId()) && this.spares(other));
            if (freeGiver) {
                continue;
            }
            capture.residents().stream()
                .filter(other -> !other.actorId().equals(starving.actorId()) && other.villageKey().equals(starving.villageKey())
                    && !called.contains(other.actorId()) && !atTheEdge.contains(other.actorId()) && other.position() != null
                    && other.position().getWorld() == starving.position().getWorld())
                .filter(other -> this.talk(other.actorId()).isPresent())
                .filter(this::spares)
                .min(Comparator.comparingDouble(other -> other.position().distanceSquared(starving.position())))
                .ifPresent(giver -> {
                    called.add(giver.actorId());
                    this.notice(giver, this.talk(giver.actorId()).orElseThrow(), VillagerEngagementLeaving.FEEDS_NEIGHBOUR,
                        starving.resident().identityName(), currentTick, this.engagements.graceTicks(),
                        "to feed " + starving.resident().identityName() + ", at the edge of starving with no food and no free neighbour to spare it any");
                });
        }
    }

    /** A hold another plugin has on a resident, with no notice yet. */
    /** Ends this resident's current external talk at its verified flight start, including an ongoing invitation hold. */
    void threatFlight(ActorId actor, long tick) {
        this.engagements.activeFor(actor).filter(talk -> !talk.holder().equals(VillagerOwnership.PLUGIN_KEY)).ifPresent(talk -> {
            if (talk.leaving().isEmpty()) {
                this.engagements.leave(actor, new VillagerEngagementLeaving(THREAT_FLIGHT, "", tick, tick));
            }
            this.engagements.end(talk.engagementId(), VillagerEngagementState.RELEASED);
        });
    }

    private Optional<VillagerEngagementStatus> talk(final ActorId actorId) {
        return this.engagements.activeFor(actorId)
            .filter(hold -> !hold.holder().equals(VillagerOwnership.PLUGIN_KEY) && hold.leaving().isEmpty());
    }

    private void notice(final VillagerResidentView view, final VillagerEngagementStatus talk, final String reason, final String forName,
        final long currentTick, final long grace, final String why) {
        if (this.engagements.leave(view.actorId(), new VillagerEngagementLeaving(reason, forName, currentTick, currentTick + grace)).isPresent()) {
            this.logger.info(view.resident().identityName() + " leaves its talk with " + talk.holder().value()
                + (grace > 0L ? " in " + grace / 20L + " s" : " now") + ": " + why + " (" + reason + ").");
        }
    }

    private boolean spares(final VillagerResidentView giver) {
        final Map<ItemKey, Integer> held = this.carried.apply(giver.actorId());
        return VillagerNeedsPolicy.FOODS.stream().anyMatch(food -> VillagerNeedsPolicy.spare(giver.professionId(), held, food) > 0);
    }

    private static boolean carriesFood(final Map<ItemKey, Integer> held) {
        return VillagerNeedsPolicy.FOODS.stream().anyMatch(food -> held.getOrDefault(food, 0) > 0);
    }
}
