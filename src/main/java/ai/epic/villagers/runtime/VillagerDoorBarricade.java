package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Difficulty;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * The door barricades of a village on Hard: the gather building's door during an alarm, and through
 * its parts each home's door for the night and every barricade left standing (on
 * Hard villagers place two blocks to block the door and remove them after the raid; live, a
 * vindicator that broke the wooden door killed everyone sheltering inside). The host calls only this
 * owner; it runs, in order each pass, the homes' night barricades ({@link VillagerHomeBarricades}),
 * the breakers' pickups ({@link VillagerBarricadeSteps}), the look for barricades left standing
 * ({@link VillagerLeftoverBarricades}), the homes' lights ({@link VillagerHomeLights}, the other half of
 * a home's night safety: a barricade keeps mobs out, a light keeps them from spawning inside), and then
 * the raid barricade, which it owns itself. Each door's record is a {@link VillagerBarricade}, and every
 * place and break goes through {@link VillagerBarricadeSteps}.
 *
 * <p>The raid barricade: once a village on Hard has been alarmed for {@link #DELAY_TICKS}, time for
 * its residents to gather inside, the two cells just inside its gather building's first hand-openable
 * doorway ({@code SurveyedDoorway#inside}, at the door's height and one above, {@link #cells}) are
 * filled with full blocks, one at a time: the awake resident nearest the doorway, standing inside the
 * building's bounds (live 2026-10-28: a placer standing outside shut itself out and was killed), that
 * carries one of {@link #BLOCKS} places it through Core, and only once every resident given a stance
 * inside the gather building ({@code VillagerRallyPoints#stance}) stands inside it (live 2026-10-28:
 * the door barricaded 20 seconds into the alarm shut out the residents still on their way, and all
 * died outside) ({@code PLACE_BLOCK} with approach, as a player places a block). A cell that is not
 * empty is left as it is. Once the alarm has been down for {@link #DELAY_TICKS}, every cell it placed
 * that still holds the block placed is broken again by the awake resident nearest it. A request that
 * is refused, fails or outlives {@link #STEP_TIMEOUT_TICKS} is tried again after {@link #RETRY_TICKS};
 * with no one carrying a block the door stays open and that is logged once per alarm. What it placed
 * lives in memory only: a restart during a raid forgets it, and the look for leftovers opens it.
 *
 * <p>Shared rules that stay here: a resident resting in broad daylight, as a night guard does, is in no
 * night a barricade is for ({@link #inItsNight}); a resident stands inside a building by its bounds
 * ({@link #inside}); and the residents a barricade drives, picks drops up with, keeps free for an
 * unbarricade or keeps behind its own shut door are reported together by {@link #activeActorIds}.
 * Server-thread only.</p>
 */
final class VillagerDoorBarricade {
    static final long DELAY_TICKS = 400L;
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    /** Ticks a door waits after a refused step before it is tried again. */
    static final long RETRY_TICKS = 200L;
    /** The longest a home's placement blocked again and again waits before it is tried once more (four minutes). */
    static final long PLACE_RETRY_LIMIT_TICKS = 4_800L;
    /** Ticks a placer's walk out of its own doorway's cells may take before it is given up. */
    static final long STEP_INSIDE_TIMEOUT_TICKS = 200L;
    static final double REACH_BLOCKS = 24.0D;
    /** Ticks between one resident's looks for a barricaded door by a bed no survey places in a house. */
    static final long SHUT_CHECK_TICKS = 200L;
    /** Ticks between a village's looks for a barricade left standing in a door nobody will open. */
    static final long LEFTOVER_CHECK_TICKS = 200L;
    /** The part of a world's day in which a resting resident is not in a night a barricade is for, in day ticks. */
    static final long DAY_FROM_TICK = 1_000L;
    static final long DAY_UNTIL_TICK = 11_000L;
    /** Refused or failed steps after which a barricade left standing is given up. */
    static final int LEFTOVER_ATTEMPTS = 3;
    /**
     * Ticks a resident that broke a barricade block is kept from a storehouse trip, so it picks the
     * dropped block up where it stands (its wishlist names the block within 200 ticks, and the
     * pickup follows) instead of walking to a chest for another.
     */
    static final long PICK_UP_TICKS = 400L;
    /** Ticks every other owner is kept off a resident whose unbarricade Core refused for a walk still running. */
    static final long DOOR_FIRST_TICKS = 400L;
    /** Ticks after which that unbarricade is asked again: time for the cancelled walk to end in Core. */
    static final long DOOR_FIRST_RETRY_TICKS = 20L;
    static final String NAVIGATION_ACTIVE = "actor_navigation_active";
    static final String PURPOSE = "villagers_barricade";
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(5);
    /** Full blocks a resident may barricade with ({@link VillagerNeedsPolicy#BARRICADE_BLOCKS}, which residents keep). */
    static final List<ItemKey> BLOCKS = VillagerNeedsPolicy.BARRICADE_BLOCKS;
    /**
     * Blocks earlier builds barricaded with, which drop nothing by hand: still opened in the morning,
     * since they only block the door (such a block may be broken when it only blocks
     * the way and is not meant to be recovered).
     */
    static final List<ItemKey> FORMER_BLOCKS = java.util.stream.Stream.of(
        "minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:stone", "minecraft:sandstone",
        "minecraft:smooth_sandstone", "minecraft:mud_bricks", "minecraft:bricks", "minecraft:stone_bricks"
    ).map(ItemKey::new).toList();

    private final VillagerGatherBuildings buildings;
    private final Logger logger;
    private final java.util.function.Function<ActorId, Optional<WorldPosition>> gatherStance;
    /** Each home's light, which keeps mobs from spawning inside; null for none. */
    private final VillagerHomeLights lights;
    /** Carries out each place and break, and the breakers' pickups. */
    private final VillagerBarricadeSteps steps;
    /** Each home's night barricade, and the door records it shares with the look for leftovers. */
    private final VillagerHomeBarricades homes;
    /** The look for barricades left standing in doors nobody would open. */
    private final VillagerLeftoverBarricades leftovers;
    /** Each village's gather building barricade during and after a raid, by village key. */
    private final Map<String, VillagerBarricade> barricades = new HashMap<>();

    VillagerDoorBarricade(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final Supplier<Instant> clock,
        final Logger logger,
        final java.util.function.Function<ActorId, Optional<WorldPosition>> gatherStance,
        final VillagerHomeLights lights,
        final VillagerShutDoors.Cells doors,
        final java.util.function.Function<String, List<int[]>> places
    ) {
        this.lights = lights;
        final VillagerShutDoors shutDoors = new VillagerShutDoors(Objects.requireNonNull(doors, "doors"),
            java.util.stream.Stream.concat(java.util.stream.Stream.concat(BLOCKS.stream(), FORMER_BLOCKS.stream()).map(ItemKey::value),
                java.util.stream.Stream.of(VillagerBarricade.GROWN_OVER)));
        this.gatherStance = Objects.requireNonNull(gatherStance, "gatherStance");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.steps = new VillagerBarricadeSteps(worldActions, inventory, outcomes, clock, logger);
        this.homes = new VillagerHomeBarricades(buildings, this.steps, shutDoors, logger);
        this.leftovers = new VillagerLeftoverBarricades(buildings, this.homes, shutDoors, Objects.requireNonNull(places, "places"), logger);
    }

    /**
     * Keeps what residents place in doors in the database, so a restart opens only those ({@link VillagerBarricadeLedger}).
     *
     * @param database the open database
     * @throws java.io.IOException when what was kept cannot be read
     */
    public void keepBarricadesIn(final ai.epic.villagers.storage.VillagerDatabase database) throws java.io.IOException {
        this.steps.ledger().keepIn(database, this.logger);
    }

    /**
     * @param buildings the villages' plans as barricades meet them: a cell a plan records is never adopted as a barricade,
     *     and a barricade recorded leaves its cell out of the plans
     */
    void buildingsKeptUp(final VillagerBarricadeLedger.Structure buildings) {
        this.steps.ledger().structure(buildings);
    }

    /** @param cells the cells the village builds and breaks, shared with the repairs ({@link VillagerCellChurn}) */
    void churn(final VillagerCellChurn cells) {
        this.steps.churn(cells);
    }

    /**
     * @param navigation Core's navigation, by which a resident standing in the home doorway it is to barricade first steps
     *     further inside ({@link VillagerHomeBarricades#walks})
     * @param outcomes that walk's end, learned from Core events
     */
    void walks(final ai.epic.core.api.navigation.NavigationService navigation, final VillagerNavigationOutcomes outcomes) {
        this.homes.walks(navigation, outcomes);
    }

    /** Allows only repeat, previously due leftover discovery to run between ordinary duty passes. */
    void phaseMaintenance(VillagerDutyMaintenance phases, java.util.function.Predicate<String> calm) {
        this.leftovers.phaseMaintenance(phases, calm);
    }

    /** @return what residents placed in doors and have not broken */
    VillagerBarricadeLedger ledger() {
        return this.steps.ledger();
    }

    /**
     * Places or removes one block a village at a time.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param alarmed villages whose alarm is up
     * @param unavailable residents that must not be sent, such as those fighting or fleeing
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> unavailable) {
        this.steps.forgetDoorFirst(currentTick);
        // The first enable's adoption of barricades standing from before the record ends on its own clock.
        this.steps.ledger().tick(currentTick);
        // A barricade block gone from its cell is on record no more, so a block a player puts back is not the village's.
        this.steps.ledger().sweep(id -> capture.villages().values().stream().map(VillagerResidentCapture.Village::world)
            .filter(world -> world.getUID().equals(id)).findFirst().orElse(null));
        this.homes.tick(currentTick, capture, unavailable,
            village -> Optional.ofNullable(this.barricades.get(village)).map(gather -> VillagerBarricade.index(gather.cells.getFirst())));
        // A breaker completes the door before collecting its individual drops.
        this.steps.tickDrops(currentTick, java.util.stream.Stream.concat(this.barricades.values().stream(), this.homes.records().values().stream())
            .filter(barricade -> barricade.pending != null || barricade.opening(currentTick)).map(barricade -> barricade.actor)
            .collect(java.util.stream.Collectors.toSet()), unavailable, capture);
        this.leftovers.tick(currentTick, capture, alarmed, unavailable, this.barricades::containsKey);
        if (this.lights != null) {
            this.lights.tick(currentTick, capture, unavailable);
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final boolean raiding = alarmed.contains(key) && village.world().getDifficulty() == Difficulty.HARD;
            VillagerBarricade barricade = this.barricades.get(key);
            if (barricade == null) {
                if (!raiding) {
                    continue;
                }
                final Optional<SurveyedBuilding> building = this.buildings.building(key);
                final Optional<List<int[]>> cells = building.flatMap(VillagerDoorBarricade::cells);
                if (cells.isEmpty()) {
                    continue;
                }
                barricade = new VillagerBarricade(cells.orElseThrow(), building.orElseThrow(), currentTick);
                this.barricades.put(key, barricade);
            }
            barricade.changedTick = raiding == barricade.raiding ? barricade.changedTick : currentTick;
            barricade.raiding = raiding;
            if (barricade.pending != null && !this.steps.ended(barricade, currentTick) || currentTick < barricade.retryTick) {
                continue;
            }
            if (currentTick - barricade.changedTick < DELAY_TICKS) {
                continue;
            }
            if (raiding) {
                this.place(key, barricade, village.world(), capture, unavailable, currentTick);
            } else if (!this.remove(key, barricade, village.world(), capture, unavailable, currentTick)) {
                this.barricades.remove(key);
            }
        }
    }

    /** @param release ends every other owner's work with a resident, so its unbarricade is the next thing Core takes */
    void releaseBeforeOpening(final java.util.function.Consumer<ActorId> release) {
        this.steps.releaseBeforeOpening(release);
    }

    /**
     * @return residents a barricade request drives, those picking their drops up, those kept free for an unbarricade
     *     a running walk held up, those behind their own still-shut door ({@link VillagerShutInHold}), those stepping out
     *     of the home doorway they are to barricade, and the lights'
     */
    Set<ActorId> activeActorIds() {
        return java.util.stream.Stream.concat(this.barricades.values().stream(), this.homes.records().values().stream())
            .filter(barricade -> barricade.pending != null)
            .map(barricade -> barricade.actor)
            .collect(java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toSet(), driven -> {
                driven.addAll(this.steps.activeActorIds());
                driven.addAll(this.homes.shutIn());
                driven.addAll(this.homes.steppingInside());
                if (this.lights != null) {
                    driven.addAll(this.lights.activeActorIds());
                }
                return Set.copyOf(driven);
            }));
    }

    /** Native items the breaker still owns, which generic village gleaning must leave in place. */
    Set<UUID> reservedItems() {
        return this.steps.reservedItems();
    }

    /** @return residents behind their own still-shut door, kept from every errand while it is opened ({@link VillagerShutInHold}) */
    Set<ActorId> shutIn() {
        return this.homes.shutIn();
    }

    /**
     * Residents that broke a barricade block within {@link #PICK_UP_TICKS}.
     *
     * @param currentTick server tick
     * @return residents to leave to pick their dropped blocks up
     */
    Set<ActorId> pickingUp(final long currentTick) {
        return this.steps.pickingUp(currentTick);
    }

    /** Forgets every barricade; a block already placed stays, and a door given up stays given up. */
    void stop() {
        this.barricades.values().forEach(this.steps::forget);
        this.barricades.clear();
        this.homes.stop();
        this.steps.stop();
        this.leftovers.stop();
        if (this.lights != null) {
            this.lights.stop();
        }
    }

    /**
     * Says, for an operator standing in a village, what the look for barricades left standing reads there now
     * ({@link VillagerLeftoverBarricades#describe}).
     *
     * @param village the village
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param cell a cell to read, or null
     * @return the lines to show
     */
    List<String> describe(
        final VillagerResidentCapture.Village village, final VillagerResidentCapture capture, final Set<String> alarmed, final int[] cell
    ) {
        return this.leftovers.describe(village, capture, alarmed, cell, this.barricades::containsKey);
    }

    /**
     * Whether a resident should barricade its home before it lies down ({@link VillagerHomeBarricades#shutsFirst}).
     *
     * @param view a resident
     * @return true when its home still waits for its barricade
     */
    boolean shutsFirst(final VillagerResidentView view) {
        return this.homes.shutsFirst(view);
    }


    /**
     * Whether a resident is in a night a barricade is for: outside its active hours, and not in
     * broad daylight. A night guard rests by day, when no zombie comes for a door; counting its rest
     * as a night kept its house sealed all day (live 2026-11-11 on the test server: the house holding village
     * 113's storehouse chest stayed shut "with a sleeper behind" every morning, and every chest trip
     * there failed).
     */
    static boolean inItsNight(final VillagerResidentView view) {
        return view.phase() != VillagerDailyPhase.ACTIVE && !broadDaylight(view.world());
    }

    /** Whether a world's clock is well inside the day, {@link #DAY_FROM_TICK} to {@link #DAY_UNTIL_TICK}. */
    static boolean broadDaylight(final World world) {
        final long time = Math.floorMod(world.getTime(), 24_000L);
        return time >= DAY_FROM_TICK && time < DAY_UNTIL_TICK;
    }

    /** Whether a block lies within a building's bounds. */
    static boolean holds(final SurveyedBuilding building, final int x, final int y, final int z) {
        return x >= building.minimum().x() && x <= building.maximum().x()
            && y >= building.minimum().y() && y <= building.maximum().y()
            && z >= building.minimum().z() && z <= building.maximum().z();
    }

    /** The two cells just inside the first hand-openable doorway, the door's height first. */
    static Optional<List<int[]>> cells(final SurveyedBuilding building) {
        return building.doorways().stream().filter(SurveyedDoorway::handOpenable).findFirst().map(doorway -> {
            final WorldPosition inside = doorway.inside();
            final int y = (int) Math.floor(doorway.door().y());
            return List.of(new int[] {block(inside.x()), y, block(inside.z())}, new int[] {block(inside.x()), y + 1, block(inside.z())});
        });
    }

    private void place(
        final String key,
        final VillagerBarricade barricade,
        final World world,
        final VillagerResidentCapture capture,
        final Set<ActorId> unavailable,
        final long currentTick
    ) {
        final Optional<VillagerResidentView> outside = capture.residents().stream()
            .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null)
            .filter(view -> this.gatherStance.apply(view.actorId()).isPresent() && !inside(barricade.building, view))
            .findFirst();
        if (outside.isPresent() && barricade.placed.isEmpty()) {
            if (!barricade.reportedWaiting) {
                barricade.reportedWaiting = true;
                this.logger.info("Village " + key + " waits to barricade its gather building's door: "
                    + outside.orElseThrow().resident().identityName() + " is not inside yet.");
            }
            return;
        }
        for (int[] cell : barricade.cells) {
            if (barricade.placed.containsKey(VillagerBarricade.index(cell)) || !VillagerPlanBlocks.gone(world.getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString())) {
                continue;
            }
            final Optional<Map.Entry<VillagerResidentView, ItemKey>> placer = residents(key, capture, unavailable, cell)
                .filter(view -> inside(barricade.building, view))
                .map(view -> Map.entry(view, this.steps.carried(view.actorId())))
                .filter(entry -> entry.getValue().isPresent())
                .map(entry -> Map.entry(entry.getKey(), entry.getValue().orElseThrow()))
                .findFirst();
            if (placer.isEmpty()) {
                if (!barricade.reportedEmpty) {
                    barricade.reportedEmpty = true;
                    this.logger.info("Village " + key + " cannot barricade its gather building's door: no one inside carries a block.");
                }
                return;
            }
            final Block block = world.getBlockAt(cell[0], cell[1], cell[2]);
            this.steps.submit(barricade, placer.orElseThrow().getKey(), world, cell, WorldActionKind.PLACE_BLOCK,
                Optional.of(placer.orElseThrow().getValue()), block.getType().getKey().toString(), currentTick);
            barricade.placing = placer.orElseThrow().getValue().value();
            return;
        }
    }

    /** @return whether a placed block is still to be broken */
    private boolean remove(
        final String key,
        final VillagerBarricade barricade,
        final World world,
        final VillagerResidentCapture capture,
        final Set<ActorId> unavailable,
        final long currentTick
    ) {
        for (int[] cell : barricade.cells) {
            final String placed = barricade.placed.get(VillagerBarricade.index(cell));
            if (placed == null) {
                continue;
            }
            final String now = world.getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString();
            if (!VillagerBarricade.stillPlaced(placed, now)) {
                barricade.placed.remove(VillagerBarricade.index(cell));
                continue;
            }
            final Optional<VillagerResidentView> breaker = residents(key, capture, unavailable, cell).findFirst();
            breaker.ifPresent(view -> this.steps.submit(barricade, view, world, cell, WorldActionKind.BREAK_BLOCK, Optional.empty(), now, currentTick));
            return true;
        }
        return false;
    }

    /** Awake residents of the village near a cell, nearest first. */
    static java.util.stream.Stream<VillagerResidentView> residents(
        final String key,
        final VillagerResidentCapture capture,
        final Set<ActorId> unavailable,
        final int[] cell
    ) {
        return capture.residents().stream()
            .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null)
            .filter(view -> !unavailable.contains(view.actorId()))
            .filter(view -> distanceSquared(view, cell) <= REACH_BLOCKS * REACH_BLOCKS)
            .sorted(Comparator.comparingDouble(view -> distanceSquared(view, cell)));
    }

    /** Whether a resident stands within the building's bounds, so it is shut in, not out. */
    static boolean inside(final SurveyedBuilding building, final VillagerResidentView view) {
        final double x = view.position().getX();
        final double y = view.position().getY();
        final double z = view.position().getZ();
        return x >= building.minimum().x() && x < building.maximum().x() + 1.0D
            && y >= building.minimum().y() && y < building.maximum().y() + 1.0D
            && z >= building.minimum().z() && z < building.maximum().z() + 1.0D;
    }

    static double distanceSquared(final VillagerResidentView view, final int[] cell) {
        final double dx = view.position().getX() - (cell[0] + 0.5D);
        final double dy = view.position().getY() - cell[1];
        final double dz = view.position().getZ() - (cell[2] + 0.5D);
        return dx * dx + dy * dy + dz * dz;
    }

    private static int block(final double coordinate) {
        return (int) Math.floor(coordinate);
    }

}
