package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Has each resident light its dark home with a torch, so no mob spawns inside it at night (the maintainer,
 * 2026-10-28: villagers live through a zombie night by staying inside; live the same night, three
 * residents of a barricaded house were killed in their beds by zombies that spawned in its dark
 * rooms, a spot by a bed at light level 0).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each resident whose bed lies in a surveyed building
 * ({@link VillagerGatherBuildings#surveyed}) has its home looked at: it is dark while some cell in
 * its box, from a block below the bed's height to two above ({@link #FLOOR_BELOW}, {@link
 * #FLOOR_ABOVE}, so not the roof's top), is one a mob may spawn in at night: empty with an empty
 * cell above and a solid floor, at block light 0 ({@link Cells}; the sky's light does not keep a
 * monster from spawning at night; live 2026-10-28: the bed of a house was lit and a corner was not,
 * where Penelope died, and 2.102ag looked only above the bed). A resident of
 * a dark home needs one of {@link VillagerGuardKit#LIGHTS} ({@link #wishes}, a {@code LIGHT}
 * {@code NEED} merged into its wishlist, which a crafter fills with a torch); one that carries one,
 * is awake or on its way home, stands inside the house, and is driven by no other owner takes the
 * light in hand and stands it on the floor ({@code PLACE_BLOCK} against the block below, with
 * approach) in the dark cell nearest its bed that is not one of the door's barricade cells
 * ({@link VillagerDoorBarricade#cells}), until none is left. One light at a time per
 * house; a refused, failed or overdue step ({@link #STEP_TIMEOUT_TICKS}) leaves the house for
 * {@link #RETRY_TICKS}. Each step is logged, and whether each home is lit or dark when that changes.
 * Passive home surveys may run on the nine server ticks before a due check. Their observations
 * serve only a resident who still cannot place a light. The ordinary due pass reads an actionable
 * room in full, polls original steps, and owns wishes, equipment selection and placement.
 * Driven residents are reported by
 * {@link #activeActorIds}. Server-thread only.</p>
 */
final class VillagerHomeLights {
    static final long CHECK_PERIOD_TICKS = 100L;
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    static final long RETRY_TICKS = 1_200L;
    /** The largest house box looked over, in cells, so a survey's odd box costs little. */
    static final int MAXIMUM_CELLS = 4_096;
    /** Floor levels below the bed's height looked over. */
    static final int FLOOR_BELOW = 1;
    /** Floor levels above the bed's height looked over. */
    static final int FLOOR_ABOVE = 2;
    static final String PURPOSE = "villagers_home_light";
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(5);

    /** The world reads the owner needs; production reads Paper's blocks. */
    interface Cells {
        /** @return the light blocks give at a cell, 0 to 15 */
        int blockLight(World world, int x, int y, int z);

        /** @return the block key at a cell */
        String key(World world, int x, int y, int z);

        /** @return whether a cell is solid enough to stand a torch on */
        boolean solid(World world, int x, int y, int z);
    }

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerGatherBuildings buildings;
    private final Cells cells;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<ActorId, VillagerWish> needs = new HashMap<>();
    /** The step running in Core, by the actor placing it. */
    private final Map<ActorId, Step> steps = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    /** What was last reported of each resident's home. */
    private final Map<ActorId, String> reported = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /** One passive survey for the next deadline; coordinates are private to the light owner. */
    private record Survey(UUID identity, World world, String village, SurveyedBuilding house, Optional<int[]> dark) { }
    private final Map<ActorId, Survey> surveys = new HashMap<>();
    private final List<Runnable> callbacks = new java.util.ArrayList<>();
    private VillagerSurveySchedule.Later later;
    private java.util.function.LongSupplier serverTick;
    private java.util.function.Predicate<World> awakeWorld;
    private long generation;
    private long preparedFor = Long.MIN_VALUE;

    /** Installs server-thread scheduling and the host's live park/rest/world checks. */
    void phaseSurveys(final VillagerSurveySchedule.Later later, final java.util.function.LongSupplier tick,
                      final java.util.function.Predicate<World> awakeWorld) {
        this.later = Objects.requireNonNull(later);
        this.serverTick = Objects.requireNonNull(tick);
        this.awakeWorld = Objects.requireNonNull(awakeWorld);
    }

    /** Cancels pending reads and discards all observations from this scheduling epoch. */
    void suspendSurveys() {
        generation++;
        callbacks.forEach(Runnable::run);
        callbacks.clear();
        surveys.clear();
        preparedFor = Long.MIN_VALUE;
    }

    VillagerHomeLights(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final Cells cells,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.cells = Objects.requireNonNull(cells, "cells");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Paper's blocks: block light, the block's key, and whether it is solid. */
    static Cells paper() {
        return new Cells() {
            @Override
            public int blockLight(final World world, final int x, final int y, final int z) {
                return world.getBlockAt(x, y, z).getLightFromBlocks();
            }

            @Override
            public String key(final World world, final int x, final int y, final int z) {
                return world.getBlockAt(x, y, z).getType().getKey().toString();
            }

            @Override
            public boolean solid(final World world, final int x, final int y, final int z) {
                return world.getBlockAt(x, y, z).getType().isSolid();
            }
        };
    }

    /**
     * Ends finished steps and, once a check is due, lists needs and starts new lights.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param unavailable residents another owner drives now
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> unavailable) {
        for (Map.Entry<ActorId, Step> entry : Map.copyOf(this.steps).entrySet()) {
            final Step step = entry.getValue();
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(step.request());
            if (outcome.isEmpty() && currentTick < step.tick() + STEP_TIMEOUT_TICKS) {
                continue;
            }
            this.outcomes.forget(step.request());
            this.steps.remove(entry.getKey());
            if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                this.logger.info(step.what() + ": lit.");
            } else {
                this.restUntil.put(step.house(), currentTick + RETRY_TICKS);
                this.logger.info(step.what() + ": not lit, " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + ".");
            }
        }
        if (!capture.complete()) {
            suspendSurveys();
            return;
        }
        if (currentTick < this.nextCheckTick) {
            if (later != null && currentTick + VillagerRuntimeHost.PERIOD_TICKS == nextCheckTick && preparedFor != nextCheckTick) {
                prepare(currentTick, capture, unavailable);
            }
            return;
        }
        if (preparedFor != currentTick) suspendSurveys();
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.needs.clear();
        for (VillagerResidentView view : capture.residents()) {
            final int bedX = view.resident().owner().bedX();
            final int bedY = view.resident().owner().bedY();
            final int bedZ = view.resident().owner().bedZ();
            final Optional<SurveyedBuilding> house = house(view);
            final Survey prior = surveys.remove(view.actorId());
            final Optional<int[]> dark = house.flatMap(found -> {
                if (prior != null && prior.world() == view.world() && prior.village().equals(view.villageKey())
                    && prior.identity().equals(view.resident().identityId()) && prior.house() == found
                    && passive(view, found, unavailable) && loaded(view.world(), found)
                    && prior.dark().map(cell -> spawnable(view.world(), cell[0], cell[1], cell[2])).orElse(true)) {
                    return prior.dark();
                }
                return spot(view.world(), found, bedX, bedY, bedZ);
            });
            this.report(view, house, dark);
            if (dark.isEmpty()) {
                continue;
            }
            final Map<ItemKey, Integer> carried = this.inventory.snapshot(view.actorId()).value()
                .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
            final Optional<ItemKey> light = VillagerGuardKit.LIGHTS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
            if (light.isEmpty()) {
                this.needs.put(view.actorId(), new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.LIGHT,
                    VillagerGuardKit.LIGHTS, 1, 0, "a resident needs a torch to light its home"));
                continue;
            }
            final String houseKey = view.villageKey() + "|" + house.orElseThrow().minimum();
            if (view.phase() == VillagerDailyPhase.SLEEPING || view.position() == null || unavailable.contains(view.actorId())
                || this.steps.containsKey(view.actorId()) || this.restUntil.containsKey(houseKey)
                || this.steps.values().stream().anyMatch(step -> step.house().equals(houseKey))
                || !VillagerDoorBarricade.inside(house.orElseThrow(), view)) {
                continue;
            }
            this.place(view, light.orElseThrow(), dark.orElseThrow(), houseKey, currentTick);
        }
        suspendSurveys();
    }

    private Optional<SurveyedBuilding> house(final VillagerResidentView view) {
        final var bed = view.resident().owner();
        return buildings.surveyed(view.villageKey()).stream()
            .filter(building -> VillagerDoorBarricade.holds(building, bed.bedX(), bed.bedY(), bed.bedZ())).findFirst();
    }

    /** These residents cannot start placement, regardless of what they carry. */
    private static boolean passive(final VillagerResidentView view, final SurveyedBuilding house, final Set<ActorId> unavailable) {
        return view.phase() == VillagerDailyPhase.SLEEPING || view.position() == null || unavailable.contains(view.actorId())
            || !VillagerDoorBarricade.inside(house, view);
    }

    private static boolean loaded(final World world, final SurveyedBuilding house) {
        final int minX = (int) Math.floor(house.minimum().x()) >> 4, maxX = (int) Math.floor(house.maximum().x()) >> 4;
        final int minZ = (int) Math.floor(house.minimum().z()) >> 4, maxZ = (int) Math.floor(house.maximum().z()) >> 4;
        if (!world.getUID().equals(house.minimum().worldId()) || (long)(maxX - minX + 1) * (maxZ - minZ + 1) > MAXIMUM_CELLS) return false;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x, z)) return false;
            }
        }
        return true;
    }

    /** A stable tick per resident, with at most nine callbacks and no catch-up or world loading. */
    private void prepare(final long tick, final VillagerResidentCapture capture, final Set<ActorId> unavailable) {
        suspendSurveys();
        final long currentGeneration = generation;
        preparedFor = nextCheckTick;
        final Map<Integer,List<VillagerResidentView>> groups = new java.util.TreeMap<>();
        for (final var view : capture.residents()) {
            final var found = house(view);
            if (found.isEmpty() || !passive(view, found.orElseThrow(), unavailable)) continue;
            final int slot = 1 + Math.floorMod(view.actorId().value().hashCode(), (int) VillagerRuntimeHost.PERIOD_TICKS - 1);
            groups.computeIfAbsent(slot, ignored -> new java.util.ArrayList<>()).add(view);
        }
        groups.forEach((slot, views) -> callbacks.add(later.schedule(slot,
            () -> observePassive(tick + slot, currentGeneration, views, unavailable))));
    }

    /** Observes only currently loaded rooms on the scheduled native tick; never selects a worker or places a light. */
    private void observePassive(final long tick, final long expectedGeneration, final List<VillagerResidentView> views,
                                final Set<ActorId> unavailable) {
        if (generation != expectedGeneration || serverTick.getAsLong() != tick) return;
        for (final var view : views) {
            if (!awakeWorld.test(view.world())) continue;
            final var candidate = house(view);
            if (candidate.isEmpty()) continue;
            final var room = candidate.orElseThrow();
            if (!passive(view, room, unavailable) || !loaded(view.world(), room)) continue;
            final var bed = view.resident().owner();
            final var dark = spot(view.world(), room, bed.bedX(), bed.bedY(), bed.bedZ());
            surveys.put(view.actorId(), new Survey(view.resident().identityId(), view.world(), view.villageKey(), room, dark));
        }
    }

    /**
     * @param actorId a resident
     * @return its need for a light while its home is dark and it carries none
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return Optional.ofNullable(this.needs.get(actorId)).map(List::of).orElse(List.of());
    }

    /** @return residents placing a light now */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.steps.keySet());
    }

    /** Forgets every step and need; a step already submitted finishes in Core. */
    void stop() {
        suspendSurveys();
        this.steps.values().forEach(step -> this.outcomes.forget(step.request()));
        this.steps.clear();
        this.needs.clear();
        this.restUntil.clear();
        this.reported.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** The cell of the house a mob may spawn in that is nearest the bed, clear of the door's barricade cells. */
    private Optional<int[]> spot(final World world, final SurveyedBuilding house, final int bedX, final int bedY, final int bedZ) {
        final int minX = (int) Math.floor(house.minimum().x());
        final int minY = Math.max((int) Math.floor(house.minimum().y()), bedY - FLOOR_BELOW);
        final int minZ = (int) Math.floor(house.minimum().z());
        final int maxX = (int) Math.floor(house.maximum().x());
        final int maxY = Math.min((int) Math.floor(house.maximum().y()), bedY + FLOOR_ABOVE);
        final int maxZ = (int) Math.floor(house.maximum().z());
        if ((long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1) > MAXIMUM_CELLS) {
            return Optional.empty();
        }
        final List<int[]> door = VillagerDoorBarricade.cells(house).orElse(List.of());
        int[] best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    final int distance = (x - bedX) * (x - bedX) + (y - bedY) * (y - bedY) + (z - bedZ) * (z - bedZ);
                    if (distance >= bestDistance || !this.spawnable(world, x, y, z) || door(door, x, y, z)) {
                        continue;
                    }
                    best = new int[] {x, y, z};
                    bestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether a mob may spawn in a cell at night: empty, empty above, a solid floor, and no block light. */
    private boolean spawnable(final World world, final int x, final int y, final int z) {
        return "minecraft:air".equals(this.cells.key(world, x, y, z)) && "minecraft:air".equals(this.cells.key(world, x, y + 1, z))
            && this.cells.solid(world, x, y - 1, z) && this.cells.blockLight(world, x, y, z) == 0;
    }

    /** Logs whether a resident's home is lit, dark, or not a surveyed house, each time that changes. */
    private void report(final VillagerResidentView view, final Optional<SurveyedBuilding> house, final Optional<int[]> dark) {
        final String state = house.isEmpty() ? "its bed is in no surveyed house" : dark.isPresent() ? "dark" : "lit";
        if (state.equals(this.reported.put(view.actorId(), state))) {
            return;
        }
        this.logger.info("Home of " + view.resident().identityName() + ": " + state
            + dark.map(cell -> " at " + cell[0] + "," + cell[1] + "," + cell[2]).orElse("") + ".");
    }

    private static boolean door(final List<int[]> door, final int x, final int y, final int z) {
        return door.stream().anyMatch(cell -> cell[0] == x && cell[1] == y && cell[2] == z);
    }

    private void place(final VillagerResidentView view, final ItemKey light, final int[] cell, final String house, final long currentTick) {
        final String what = view.resident().identityName() + " lights its home with " + light.value() + " at "
            + cell[0] + "," + cell[1] + "," + cell[2];
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, view.actorId(), Optional.of(light)).succeeded()) {
            this.restUntil.put(house, currentTick + RETRY_TICKS);
            this.logger.info(what + " refused: could not take it in hand.");
            return;
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), view.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(view.world(), cell[0], cell[1], cell[2]), Optional.of(light), "minecraft:air",
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.of(BlockSide.DOWN),
            Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            this.restUntil.put(house, currentTick + RETRY_TICKS);
            this.logger.info(what + " refused: " + submitted.code() + ".");
            return;
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.steps.put(view.actorId(), new Step(request, house, what, currentTick));
        this.logger.info(what + ".");
    }

    private record Step(UUID request, String house, String what, long tick) {
    }
}
