package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.StateService;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Gives residents meal breaks, so they eat what they carry and heal after damage as a player does:
 * every on-duty guard, and every awake resident off duty that carries food (live 2026-10-28: a
 * forester hurt in a berry bush stayed at food 16 and never healed, as residents worked without
 * ever standing idle long enough to eat).
 *
 * <p>Residents run a player's hunger ({@code VillagerConductPolicy.hungerMode}): Core regenerates
 * health from food as a player's, slowly at {@link #MEAL_FOOD_LEVEL} food or more and quickly when
 * saturated, and its food-recovery reflex eats carried food, but only while the body stands with no
 * request. A patrol or a work session is one long run of requests, so every
 * {@link #CHECK_PERIOD_TICKS} this reads each such resident's food ({@code state().hunger}), and once
 * it falls below {@link #MEAL_FOOD_LEVEL} the resident takes a meal break: the host ends its patrol
 * and work, and no owner submits a new request for it until its food is back to
 * {@link #MEAL_FOOD_LEVEL} or {@link #MEAL_TIMEOUT_TICKS} pass; the next check then waits a full
 * period. A resident off duty that carries
 * none of {@link VillagerNeedsPolicy#FOODS} (Core's inventory) stops only once its food is down to
 * {@link #STARVING_FOOD_LEVEL}, and then stays stopped, {@link #FETCH_TIMEOUT_TICKS} at a time with no
 * work in between, until it carries food or its food is above that level ({@link #starvingActorIds};
 * the host lets food work through with {@link #allowingFoodWork} and {@code VillagerCallHome} walks
 * one far out back to its village), and the storehouse and its
 * neighbours may serve a resident on a break ({@link #notEating}; a starving
 * resident gets food from the village storage, not only from neighbours; live, a wall builder 70
 * blocks out starved while the storehouse skipped it as busy). One of those whose food is down to
 * {@link #EDGE_FOOD_LEVEL} is at the edge ({@link #edgeActorIds}): it gets no work at all, food work included,
 * and waits for food where it is, or at home once {@code VillagerCallHome} has walked it there (the maintainer,
 * 2026-11-13: "Stop and wait at the edge", after three farmers of a hill village worked themselves to
 * death at food work). It stays there until its food bar is above {@link #STARVING_FOOD_LEVEL}, whatever it
 * carries: one handed food eats it on a meal break first. Asleep it is still at the edge ({@link #atTheEdgeActorIds});
 * only an awake one is held from work. A resident whose food Core cannot read stays what it was when last read: not
 * read is not fed. The stop and the return to work are each logged once, and each change of a resident's hunger is
 * told to the {@link HungerSink} once (Villagers API 3.1 resident events; Minds, as director, 2026-11-14): starving
 * when it stops work to fetch food, at the edge when it stops all work, and fed when its food bar is above
 * {@link #STARVING_FOOD_LEVEL} again after either. A resident given food it has not eaten yet stays starving. The
 * sink is told and nothing waits on it.
 * A resident that is fighting, fleeing, already eating, or
 * held for a conversation is not checked. Villagers supplies no food (residents
 * start with nothing); a resident short of food wishes for it ({@link VillagerWishlists}).
 * Server-thread only.</p>
 */
public final class VillagerMealBreaks {
    static final int MEAL_FOOD_LEVEL = 18;
    static final long CHECK_PERIOD_TICKS = 100L;
    static final long MEAL_TIMEOUT_TICKS = 400L;
    /** Food at or below which a resident carrying none stops work to fetch some (a player's sprint limit). */
    static final int STARVING_FOOD_LEVEL = 6;
    /**
     * Food at or below which a starving resident does no work at all. Four food points are 16 of Core's
     * exhaustion, a player's figures: 320 jumps at 0.05, or one climb of 70 blocks taken at a sprinting jump
     * (0.2 each, 14), the dearest way home seen (Greenhollow, 2026-11-13). Standing still spends nothing, so a
     * resident stopped here does not reach food 0 by any walk or work of Villagers but the one walk home.
     */
    static final int EDGE_FOOD_LEVEL = 4;
    /** How long a starving resident's break lasts, for the storehouse or a neighbour to bring it food. */
    static final long FETCH_TIMEOUT_TICKS = 1_200L;

    private final StateService state;
    private final ai.epic.core.api.inventory.InventoryService inventory;
    private final Map<ActorId, Long> mealDeadline = new HashMap<>();
    private final Map<ActorId, Long> nextCheckTick = new HashMap<>();
    /** Residents on a break because they starve and carry no food; their break lasts until they have eaten. */
    private final Set<ActorId> starving = new HashSet<>();
    /** Residents whose food fell to {@link #EDGE_FOOD_LEVEL} while starving and who have not eaten since: no work at all. */
    private final Set<ActorId> edge = new HashSet<>();
    /** Those of {@link #edge} awake this pass, whom every owner sees as busy. */
    private final Set<ActorId> edgeNow = new HashSet<>();
    private final java.util.logging.Logger logger;
    /** Each resident's hunger as last told: starving or at the edge; absent while fed. */
    private final Map<ActorId, ai.epic.villagers.api.VillagerResidentEventKind> hunger = new HashMap<>();
    private HungerSink hungerSink = (resident, kind) -> { };

    /** Hears a resident's hunger change: {@code STARVING}, {@code AT_THE_EDGE} or {@code FED}. Server thread. */
    @FunctionalInterface
    public interface HungerSink {
        /**
         * @param resident the resident
         * @param kind what its hunger became
         */
        void hunger(ai.epic.villagers.population.VillagerResident resident, ai.epic.villagers.api.VillagerResidentEventKind kind);
    }

    /**
     * Creates the upkeep pass.
     *
     * @param state Core state service for hunger reads
     * @param inventory Core inventory, for whether a resident off duty carries food
     */
    public VillagerMealBreaks(final StateService state, final ai.epic.core.api.inventory.InventoryService inventory) {
        this(state, inventory, java.util.logging.Logger.getLogger(VillagerMealBreaks.class.getName()));
    }

    /**
     * Creates the upkeep pass.
     *
     * @param state Core state service for hunger reads
     * @param inventory Core inventory, for whether a resident off duty carries food
     * @param logger where a stop at the edge and the return to work are said
     */
    public VillagerMealBreaks(
        final StateService state, final ai.epic.core.api.inventory.InventoryService inventory, final java.util.logging.Logger logger
    ) {
        this.state = java.util.Objects.requireNonNull(state, "state");
        this.inventory = java.util.Objects.requireNonNull(inventory, "inventory");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
    }

    /** @param sink hears each change of a resident's hunger */
    public void onHunger(final HungerSink sink) {
        this.hungerSink = java.util.Objects.requireNonNull(sink, "sink");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param episodes open reflex episodes by resident
     * @param held residents a conversation hold owns
     * @return the guards whose meal began and the meals running
     */
    public UpkeepSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes,
        final Set<ActorId> held
    ) {
        if (!capture.complete()) {
            return new UpkeepSummary(List.of(), this.mealDeadline.size());
        }
        final Set<ActorId> onDuty = new HashSet<>();
        final Set<ActorId> foodless = new HashSet<>();
        capture.residents().stream()
            .filter(view -> view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE)
            .forEach(view -> {
                onDuty.add(view.actorId());
                if (!view.onDuty() && !this.carriesFood(view.actorId())) {
                    foodless.add(view.actorId());
                }
            });
        this.nextCheckTick.keySet().retainAll(onDuty);
        for (Map.Entry<ActorId, Long> meal : Map.copyOf(this.mealDeadline).entrySet()) {
            final ActorId actorId = meal.getKey();
            if (onDuty.contains(actorId) && this.starving.contains(actorId) && !this.state.hunger(actorId).succeeded()) {
                // Not read is not fed: one that starved when last read stays on its break until its food is read again
                // (live 2026-11-13: bodies that could not be read counted as starving no more).
                this.mealDeadline.put(actorId, Math.max(meal.getValue(), currentTick + CHECK_PERIOD_TICKS));
            } else if (onDuty.contains(actorId) && this.starving.contains(actorId) && currentTick >= meal.getValue()
                && foodless.contains(actorId) && this.starving(actorId)) {
                // Still starving with nothing to eat: its break goes on with no work in between (Minds, 2026-11-12,
                // after two residents starved at work), so only food work, which the host lets through, drains it.
                this.mealDeadline.put(actorId, currentTick + FETCH_TIMEOUT_TICKS);
            } else if (onDuty.contains(actorId) && this.starving.contains(actorId) && !foodless.contains(actorId) && !this.fed(actorId)) {
                // It was given food and has not eaten it yet: its break goes on as a meal, so it eats before it works
                // (live 2026-11-13: Reed "works again" at food 3 the moment he carried food).
                this.starving.remove(actorId);
                this.mealDeadline.put(actorId, currentTick + MEAL_TIMEOUT_TICKS);
            } else if (!onDuty.contains(actorId) || currentTick >= meal.getValue() || this.fed(actorId)
                || this.starving.contains(actorId) && !this.starving(actorId)) {
                this.mealDeadline.remove(actorId);
                this.starving.remove(actorId);
                this.nextCheckTick.put(actorId, currentTick + CHECK_PERIOD_TICKS);
            }
        }
        final List<ActorId> meals = new ArrayList<>();
        for (ActorId actorId : onDuty) {
            if (this.mealDeadline.containsKey(actorId) || episodes.containsKey(actorId)
                || held.contains(actorId)
                || currentTick < this.nextCheckTick.getOrDefault(actorId, 0L)) {
                continue;
            }
            this.nextCheckTick.put(actorId, currentTick + CHECK_PERIOD_TICKS);
            final boolean fetch = foodless.contains(actorId);
            if (fetch ? this.starving(actorId) : !this.fed(actorId)) {
                this.mealDeadline.put(actorId, currentTick + (fetch ? FETCH_TIMEOUT_TICKS : MEAL_TIMEOUT_TICKS));
                if (fetch) {
                    this.starving.add(actorId);
                }
                meals.add(actorId);
            }
        }
        this.edge(capture);
        return new UpkeepSummary(List.copyOf(meals), this.mealDeadline.size());
    }

    /**
     * Moves residents onto and off the edge by their food bar, and says each change once. One is put there when it
     * starves with none carried and its food is down to {@link #EDGE_FOOD_LEVEL}; it stays until its bar is above
     * {@link #STARVING_FOOD_LEVEL}, whatever it carries by then (live 2026-11-13: Reed went back to work at food 2
     * the moment his break ended, without having eaten).
     */
    private void edge(final VillagerResidentCapture capture) {
        final Set<ActorId> seen = new HashSet<>();
        this.edgeNow.clear();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            seen.add(actorId);
            final int food = this.food(actorId);
            if (this.edge.contains(actorId)) {
                if (food > STARVING_FOOD_LEVEL) {
                    this.edge.remove(actorId);
                    this.logger.info(view.resident().identityName() + " has eaten (food " + food + ") and works again.");
                }
            } else if (this.starving.contains(actorId) && food >= 0 && food <= EDGE_FOOD_LEVEL) {
                this.edge.add(actorId);
                this.logger.info(view.resident().identityName() + " is at the edge of starving (food " + food
                    + ", none carried): it stops all work, food work too, and waits for food from a neighbour, a harvest, a trader or a player.");
            }
            // Asleep or resting it is nobody's to drive anyway; only an awake one is held.
            if (this.edge.contains(actorId) && (view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE)) {
                this.edgeNow.add(actorId);
            }
            this.tellHunger(view, food);
        }
        this.edge.retainAll(seen);
        this.hunger.keySet().retainAll(seen);
    }

    /** Tells the sink once when a resident's hunger changes; an unreadable food bar changes nothing. */
    private void tellHunger(final VillagerResidentView view, final int food) {
        final ActorId actorId = view.actorId();
        final ai.epic.villagers.api.VillagerResidentEventKind was = this.hunger.get(actorId);
        final ai.epic.villagers.api.VillagerResidentEventKind now;
        if (food < 0) {
            now = was;
        } else if (this.edge.contains(actorId)) {
            now = ai.epic.villagers.api.VillagerResidentEventKind.AT_THE_EDGE;
        } else if (food > STARVING_FOOD_LEVEL) {
            now = null;
        } else if (this.starving.contains(actorId) && was == null) {
            now = ai.epic.villagers.api.VillagerResidentEventKind.STARVING;
        } else {
            now = was;
        }
        if (now == was) {
            return;
        }
        if (now == null) {
            this.hunger.remove(actorId);
        } else {
            this.hunger.put(actorId, now);
        }
        this.hungerSink.hunger(view.resident(), now == null ? ai.epic.villagers.api.VillagerResidentEventKind.FED : now);
    }

    /**
     * Whether a resident's food bar is down to where it would stop work to fetch food, read now: for a resident held by a
     * request, whom the meal breaks do not check (villagers-review, 2026-11-15: a hired guard could starve at work).
     *
     * @param actorId a resident
     * @return whether its food is at or below {@link #STARVING_FOOD_LEVEL}; false when Core cannot read it
     */
    public boolean lowOnFood(final ActorId actorId) {
        final int food = this.food(actorId);
        return food >= 0 && food <= STARVING_FOOD_LEVEL;
    }

    /**
     * @param actorId a resident
     * @return whether its food bar is at or below {@link #EDGE_FOOD_LEVEL} now, read whether or not a break checks it
     */
    public boolean atTheEdgeByFood(final ActorId actorId) {
        final int food = this.food(actorId);
        return food >= 0 && food <= EDGE_FOOD_LEVEL;
    }

    /**
     * @param actorId a resident
     * @return its food bar now, 0 to 20, empty when Core cannot read it
     */
    OptionalInt foodLevel(final ActorId actorId) {
        final int food = this.food(actorId);
        return food < 0 ? OptionalInt.empty() : OptionalInt.of(food);
    }

    /** @return a resident's food level, -1 when Core cannot read it */
    private int food(final ActorId actorId) {
        final ApiResult<HungerSnapshot> hunger = this.state.hunger(actorId);
        return hunger.succeeded() ? hunger.value().map(HungerSnapshot::foodLevel).orElse(-1) : -1;
    }

    /** @return residents on a meal break, whose new requests the host withholds */
    public Set<ActorId> eatingActorIds() {
        return Set.copyOf(this.mealDeadline.keySet());
    }

    /**
     * Leaves out of a busy set the residents on a meal break, so the storehouse and their neighbours
     * may still bring them food.
     *
     * @param busy residents other owners drive
     * @return those of them not on a meal break
     */
    public Set<ActorId> notEating(final Set<ActorId> busy) {
        final Set<ActorId> left = new HashSet<>(busy);
        left.removeAll(this.mealDeadline.keySet());
        left.removeAll(this.edgeNow);
        return left;
    }

    /** @return residents on a break because they starve and carry no food */
    public Set<ActorId> starvingActorIds() {
        return Set.copyOf(this.starving);
    }

    /**
     * @return every resident at the edge, asleep or awake: for an owner that asks whether a village's farmers are
     *     at the edge, which a farmer does not stop being by going to bed (live 2026-11-13: two stand-ins were released
     *     as "above the edge again" when their farmers' day ended)
     */
    public Set<ActorId> atTheEdgeActorIds() {
        return Set.copyOf(this.edge);
    }

    /** @return the awake residents at the edge, who get no work at all until their food is above {@link #STARVING_FOOD_LEVEL} */
    public Set<ActorId> edgeActorIds() {
        return Set.copyOf(this.edgeNow);
    }

    /**
     * Leaves out of a busy set the residents that starve with nothing to eat, for the owners whose work gets food:
     * gathering berries and seed, picking food up, field work and baking; the host lets the building of a farm plot
     * through the same way. Every other owner sees them as busy, and one at the edge stays busy for these too.
     *
     * @param busy residents other owners drive, the meal breaks among them
     * @return those of them not starving, and those at the edge
     */
    public Set<ActorId> allowingFoodWork(final Set<ActorId> busy) {
        final Set<ActorId> left = new HashSet<>(busy);
        left.removeAll(this.starving);
        left.addAll(this.edgeNow);
        return left;
    }

    /** Forgets every meal. */
    public void stop() {
        this.starving.clear();
        this.edge.clear();
        this.edgeNow.clear();
        this.hunger.clear();
        this.mealDeadline.clear();
        this.nextCheckTick.clear();
    }

    private boolean carriesFood(final ActorId actorId) {
        return this.inventory.aggregateCounts(actorId).value()
            .map(counts -> VillagerNeedsPolicy.FOODS.stream().anyMatch(food -> counts.getOrDefault(food, 0) > 0))
            .orElse(false);
    }

    /** Whether a resident's food is down to {@link #STARVING_FOOD_LEVEL}; an unreadable one is not. */
    private boolean starving(final ActorId actorId) {
        final ApiResult<HungerSnapshot> hunger = this.state.hunger(actorId);
        return hunger.succeeded()
            && hunger.value().map(snapshot -> snapshot.foodLevel() <= STARVING_FOOD_LEVEL).orElse(false);
    }

    /** A resident counts as fed when Core cannot read its hunger, so an unreadable one keeps working. */
    private boolean fed(final ActorId actorId) {
        final ApiResult<HungerSnapshot> hunger = this.state.hunger(actorId);
        return !hunger.succeeded()
            || hunger.value().map(snapshot -> snapshot.foodLevel() >= MEAL_FOOD_LEVEL).orElse(true);
    }

    /**
     * One pass's outcome.
     *
     * @param mealsStarted residents whose meal break began this pass; the host ends their patrol and work
     * @param eating meal breaks running after the pass
     */
    public record UpkeepSummary(List<ActorId> mealsStarted, int eating) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return !this.mealsStarted.isEmpty();
        }
    }
}
