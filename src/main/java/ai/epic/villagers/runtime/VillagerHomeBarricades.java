package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.Difficulty;
import org.bukkit.World;

/**
 * Each home's door barricade for the night on Hard, and the door records every look at a home's door
 * keeps (on Hard each resident blocks its own house door at night and takes the
 * blocks down in the morning). {@link #tick} shuts a home once everyone in their night who sleeps
 * there is inside, keeps it shut while one of them sleeps, and has it opened in the morning, by its
 * placer when that one can; a door by a bed no survey places in a house is opened by the nearest of
 * those sleeping by it ({@link #openShut}). It reads, each pass, who stands behind its own still-shut
 * door and keeps them from errands for a while ({@link VillagerShutInHold}), and answers the daily
 * rhythm whether a resident must shut its home before it lies down ({@link #shutsFirst}).
 *
 * <p>Core places no block into a cell a body stands in ({@code target_obstructed}), and a resident's stand by its bed
 * can be the very cell just inside its door (live 2026-11-29 on the test server: Faye stood at 794.5,68,560.5, the cell she was to
 * fill, and was refused 66 times on six nights; her door stood open every night). So before a placement the doorway is
 * read ({@link #doorwayClear}): a placer whose own body is in the cells first walks to the surveyed standing cell
 * nearest them inside the house ({@link #furtherInside}, one durable Core walk, {@link #walks}; it counts as driven
 * meanwhile, {@link #steppingInside}), and another resident standing there is waited for. A placement blocked so, or
 * refused by Core, waits twice as long each time ({@link VillagerBarricade#nextPlaceWait}) and says what blocks it once.</p>
 *
 * <p>It owns the door records by the door's first cell ({@link #records}), which
 * {@link VillagerLeftoverBarricades} also puts doors found left standing in and works through, and the
 * doors given up as Core's to keep until a restart ({@link #abandoned}). Every step goes through
 * {@link VillagerBarricadeSteps}. The gather building's door during a raid is
 * {@link VillagerDoorBarricade}'s, and this owner leaves it alone. State lives in memory;
 * server-thread only.</p>
 */
final class VillagerHomeBarricades {
    private final VillagerGatherBuildings buildings;
    private final VillagerBarricadeSteps steps;
    private final Logger logger;
    /** Finds barricaded doors by a bed from the world alone. */
    private final VillagerShutDoors shutDoors;
    /** Keeps errands off whoever stands behind its own still-shut door while it is opened. */
    private final VillagerShutInHold shutIn;
    /** Home doors barricaded, being barricaded, or found shut and being opened, by the door's cell. */
    private final Map<String, VillagerBarricade> homes = new HashMap<>();
    /** Doors whose leftover blocks Core would not let a resident break; left alone until a restart. */
    private final Set<String> abandoned = new HashSet<>();
    /** When each resident next looks for a barricaded door by its unsurveyed home. */
    private final Map<ActorId, Long> shutChecks = new HashMap<>();
    /** Core's navigation and its walks' ends, for a placer's step out of its doorway; none set, none is asked (tests only). */
    private ai.epic.core.api.navigation.NavigationService navigation;
    private VillagerNavigationOutcomes walkOutcomes;

    /**
     * @param navigation Core's navigation, for the walk that takes a placer out of its own doorway's cells
     * @param outcomes that walk's end, learned from Core events
     */
    void walks(final ai.epic.core.api.navigation.NavigationService navigation, final VillagerNavigationOutcomes outcomes) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walkOutcomes = Objects.requireNonNull(outcomes, "outcomes");
    }

    /** @return residents walking out of their own doorway's cells before they barricade it */
    Set<ActorId> steppingInside() {
        return this.homes.values().stream().filter(home -> home.stepping != null).map(home -> home.stepper)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * @param buildings the surveyed buildings, by which a resident's house is found
     * @param steps carries out each place and break
     * @param shutDoors reads doors by a bed from the world
     * @param logger where a home shut with one block, and the end of a shut-in hold, are said
     */
    /** @return what residents placed in doors and have not broken */
    VillagerBarricadeLedger ledger() {
        return this.steps.ledger();
    }

    VillagerHomeBarricades(
        final VillagerGatherBuildings buildings, final VillagerBarricadeSteps steps, final VillagerShutDoors shutDoors, final Logger logger
    ) {
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.steps = Objects.requireNonNull(steps, "steps");
        this.shutDoors = Objects.requireNonNull(shutDoors, "shutDoors");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.shutIn = new VillagerShutInHold(logger);
    }

    /** @return the door records by the door's first cell, shared with {@link VillagerLeftoverBarricades} */
    Map<String, VillagerBarricade> records() {
        return this.homes;
    }

    /** @return the doors given up as Core's to keep, until Villagers restarts */
    Set<String> abandoned() {
        return this.abandoned;
    }

    /** @return residents behind their own still-shut door, kept from every errand while it is opened */
    Set<ActorId> shutIn() {
        return this.shutIn.held();
    }

    /** Forgets every record but the doors given up; a block already placed stays, and a step inside under way is cancelled. */
    void stop() {
        this.homes.values().forEach(this.steps::forget);
        this.homes.values().stream().filter(home -> home.stepping != null).forEach(home -> {
            this.navigation.cancel(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, home.stepper, home.stepping);
            this.walkOutcomes.forget(home.stepping);
        });
        this.homes.clear();
        this.shutChecks.clear();
        this.shutIn.stop();
    }

    /**
     * Barricades each home door for the night on Hard and opens it in the morning (
     * on Hard, where zombies break wooden doors, each resident blocks its own house door at night
     * and takes the blocks down in the morning). A resident of a village on Hard that is no longer
     * in its active hours, not held in bed, and standing inside the house its bed lies in fills the
     * two cells just inside that house's door with blocks it carries; once it is active again and
     * still inside, it breaks them. Residents sharing a house share its barricade. One request at a
     * time per house.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param unavailable residents that must not be sent
     * @param gatherDoor the door cell of a village's gather building whose raid barricade is on record, left to the raid
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> unavailable,
        final Function<String, Optional<String>> gatherDoor
    ) {
        for (VillagerBarricade home : List.copyOf(this.homes.values())) {
            if (home.pending != null) {
                this.steps.ended(home, currentTick);
            }
            if (home.stepping != null) {
                this.steppedInside(home, capture, currentTick);
            }
        }
        // A home stays shut while anyone who sleeps there is still in its night (live 2026-10-28: a
        // night guard opened the door her sleeping housemate had just barricaded, again and again).
        final Set<String> asleep = new java.util.HashSet<>();
        // A home is shut only once everyone who sleeps there is in (live 2026-10-28: Penelope
        // barricaded the house while Melanie was still out, and Melanie died outside the door).
        final Set<String> waiting = new java.util.HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            if (VillagerDoorBarricade.inItsNight(view)) {
                final Optional<SurveyedBuilding> house = this.house(view);
                this.homeDoor(view).ifPresent(door -> {
                    asleep.add(door);
                    if (view.position() == null || !VillagerDoorBarricade.inside(house.orElseThrow(), view)) {
                        waiting.add(door);
                    }
                });
            }
        }
        for (VillagerResidentView view : capture.residents()) {
            if (view.position() == null || unavailable.contains(view.actorId())) {
                continue;
            }
            final Optional<SurveyedBuilding> house = this.house(view);
            if (house.isEmpty()) {
                this.openShut(view, capture, unavailable, currentTick);
                continue;
            }
            if (view.world().getDifficulty() != Difficulty.HARD) {
                continue;
            }
            final Optional<List<int[]>> cells = house.flatMap(VillagerDoorBarricade::cells);
            if (cells.isEmpty() || !VillagerDoorBarricade.inside(house.orElseThrow(), view)) {
                continue;
            }
            final String door = VillagerBarricade.index(cells.orElseThrow().getFirst());
            final boolean night = VillagerDoorBarricade.inItsNight(view);
            if (!night && view.phase() != VillagerDailyPhase.ACTIVE) {
                // Resting in broad daylight, as a night guard does: it neither shuts its home nor opens it in its sleep.
                continue;
            }
            final Optional<String> gather = gatherDoor.apply(view.villageKey());
            if (!night && asleep.contains(door) || gather.filter(door::equals).isPresent()) {
                // The gather building's own barricade is the raid's, opened after the alarm.
                continue;
            }
            final VillagerBarricade home = night
                ? this.homes.computeIfAbsent(door, ignored -> new VillagerBarricade(cells.orElseThrow(), house.orElseThrow(), currentTick))
                : this.homes.computeIfAbsent(door, ignored -> VillagerBarricade.left(cells.orElseThrow(), house.orElseThrow(), view.world(), currentTick,
                    this.steps.ledger()));
            if (home == null || home.pending != null || home.stepping != null || currentTick < home.retryTick) {
                continue;
            }
            if (!night && home.placer != null && !home.placer.equals(view.actorId()) && home.leftoverOf == null
                && capture.byActor(home.placer).filter(placer -> placer.phase() == VillagerDailyPhase.ACTIVE && placer.position() != null
                    && !unavailable.contains(placer.actorId()) && VillagerDoorBarricade.inside(house.orElseThrow(), placer)).isPresent()) {
                // The one that placed the blocks takes them down, so the drops lie at its own feet.
                continue;
            }
            if (night && !waiting.contains(door)) {
                home.leftoverOf = null;
                this.placeAtHome(home, view, capture, currentTick);
            } else if (!this.openHome(home, view, currentTick)) {
                this.homes.remove(door);
            }
        }
        this.shutIn.update(currentTick, this.behindShutDoors(capture, asleep, currentTick));
    }

    /**
     * Which awake residents stand behind which of their own doors while it still holds a barricade
     * block and nobody who sleeps there is still in its night, for {@link VillagerShutInHold}: inside
     * the surveyed house holding their bed, whose door cells hold a barricade block on record, or, for a home
     * no survey places in a house yet (the first passes after a start), by a door within
     * {@link VillagerShutDoors#RADIUS_BLOCKS} of their bed that this owner has on record as still
     * holding a block. A door given up as Core's to keep ({@link #abandoned}) holds nobody.
     */
    private Map<String, Map<ActorId, String>> behindShutDoors(
        final VillagerResidentCapture capture, final Set<String> asleep, final long currentTick
    ) {
        final Map<String, Map<ActorId, String>> behind = new HashMap<>();
        for (VillagerResidentView view : capture.residents()) {
            if (view.position() == null || view.phase() != VillagerDailyPhase.ACTIVE) {
                continue;
            }
            final Optional<SurveyedBuilding> house = this.house(view);
            final Optional<String> door;
            if (house.isPresent()) {
                door = VillagerDoorBarricade.inside(house.orElseThrow(), view)
                    ? VillagerDoorBarricade.cells(house.orElseThrow()).filter(cells -> this.shut(view.world(), cells, currentTick)).map(cells -> VillagerBarricade.index(cells.getFirst()))
                    : Optional.empty();
            } else {
                final VillageBedOwnerKey bed = view.resident().owner();
                // Behind the door means where it stands, not where its bed is (live 2026-11-15, village 4: Kate was held
                // as behind Graham's door while she stood 50 blocks east of it).
                door = this.homes.entrySet().stream()
                    .filter(entry -> entry.getValue().building == null && !entry.getValue().placed.isEmpty())
                    .filter(entry -> near(bed, entry.getValue().cells.getFirst()) && behind(view, entry.getValue().cells))
                    .map(Map.Entry::getKey)
                    .findFirst();
            }
            door.filter(shutDoor -> !asleep.contains(shutDoor) && !this.abandoned.contains(shutDoor))
                .ifPresent(shutDoor -> behind.computeIfAbsent(shutDoor, ignored -> new HashMap<>())
                    .put(view.actorId(), view.resident().identityName()));
        }
        return behind;
    }

    /**
     * Whether any of a door's cells holds a barricade block a resident placed ({@link VillagerBarricadeLedger}): earth at a
     * door worldgen buried shuts nobody in.
     */
    private boolean shut(final World world, final List<int[]> cells, final long currentTick) {
        final VillagerBarricadeLedger ledger = this.steps.ledger();
        return cells.stream().anyMatch(cell -> {
            final String now = world.getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString();
            return VillagerBarricade.barricadeBlock(now)
                && (ledger.holds(world.getUID(), cell, now) || ledger.adopt(world, cells, cell, now, currentTick));
        });
    }

    /** Whether a door cell lies within {@link VillagerShutDoors#RADIUS_BLOCKS} across of a bed. */
    /**
     * Whether a resident stands behind a barricaded door: on the barricade's side of the door block beside its cells, along
     * the door's way through, within {@link VillagerShutDoors#RADIUS_BLOCKS} across and two up or down (villagers-review on
     * cded447b: by distance alone it took in residents standing outside; live 2026-11-15, village 4: Kate, 50 blocks east,
     * was held as behind Graham's door, and Graham, 70 blocks off, was sent to open it from where he stood). With no door
     * block beside the cells, none is.
     */
    static boolean behind(final VillagerResidentView view, final List<int[]> cells) {
        final org.bukkit.Location at = view.position();
        if (at == null || view.world() == null) {
            return false;
        }
        final int[] cell = cells.getFirst();
        for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            final int doorX = cell[0] + side[0];
            final int doorZ = cell[2] + side[1];
            if (!view.world().isChunkLoaded(doorX >> 4, doorZ >> 4)
                || !view.world().getBlockAt(doorX, cell[1], doorZ).getType().name().endsWith("_DOOR")) {
                continue;
            }
            // The barricade's side is the cell's side of the door: away from the door block, along its way through.
            final int along = side[0] != 0 ? (doorX - at.getBlockX()) * side[0] : (doorZ - at.getBlockZ()) * side[1];
            final int across = side[0] != 0 ? Math.abs(at.getBlockZ() - cell[2]) : Math.abs(at.getBlockX() - cell[0]);
            return along >= 1 && along <= VillagerShutDoors.RADIUS_BLOCKS && across <= VillagerShutDoors.RADIUS_BLOCKS
                && Math.abs(at.getBlockY() - cell[1]) <= 2;
        }
        return false;
    }

    private static boolean near(final VillageBedOwnerKey bed, final int[] cell) {
        return Math.abs(bed.bedX() - cell[0]) <= VillagerShutDoors.RADIUS_BLOCKS && Math.abs(bed.bedZ() - cell[2]) <= VillagerShutDoors.RADIUS_BLOCKS;
    }

    /**
     * Opens a barricade by the bed of an awake resident whose home no survey places in a house (live
     * 2026-10-28: the barricade itself hides a house from the survey, so a restart left residents
     * sealed in for good). It looks every {@link VillagerDoorBarricade#SHUT_CHECK_TICKS}, on any difficulty, and waits
     * while a resident of the village whose bed lies by that door is still in its night.
     */
    private void openShut(
        final VillagerResidentView view, final VillagerResidentCapture capture, final Set<ActorId> unavailable, final long currentTick
    ) {
        if (view.phase() != VillagerDailyPhase.ACTIVE) {
            return;
        }
        // A door it has begun to open it keeps at, block after block (live 2026-10-28: the upper
        // block waited for the next look, by when other work had the resident walking into it).
        for (Map.Entry<String, VillagerBarricade> opening : List.copyOf(this.homes.entrySet())) {
            final VillagerBarricade home = opening.getValue();
            if (home.building != null || !view.actorId().equals(home.opener)) {
                continue;
            }
            if (home.pending == null && currentTick >= home.retryTick && !this.openHome(home, view, currentTick)) {
                this.homes.remove(opening.getKey());
                continue;
            }
            return;
        }
        if (currentTick < this.shutChecks.getOrDefault(view.actorId(), Long.MIN_VALUE)) {
            return;
        }
        this.shutChecks.put(view.actorId(), currentTick + VillagerDoorBarricade.SHUT_CHECK_TICKS);
        final VillageBedOwnerKey bed = view.resident().owner();
        for (List<int[]> cells : this.shutDoors.near(view.world(), bed.bedX(), bed.bedY(), bed.bedZ())) {
            final int[] door = cells.getFirst();
            final boolean sleeperNear = capture.residents().stream()
                .filter(other -> other.villageKey().equals(view.villageKey()) && VillagerDoorBarricade.inItsNight(other))
                .anyMatch(other -> Math.abs(other.resident().owner().bedX() - door[0]) <= VillagerShutDoors.RADIUS_BLOCKS
                    && Math.abs(other.resident().owner().bedZ() - door[2]) <= VillagerShutDoors.RADIUS_BLOCKS);
            if (sleeperNear) {
                continue;
            }
            if (!behind(view, cells)) {
                // Only one shut in behind it opens a door from here; a door nobody is behind is the leftover look's, opened
                // by the nearest awake resident (live 2026-11-15: Graham, 70 blocks off, was given his own door to open).
                continue;
            }
            if (this.nearerHousemate(view, capture, unavailable, door)) {
                // Live 2026-11-13: Raymond, twelve blocks off on another house's ladder, was given his door while Alina stood
                // inside beside it, and the door waited on his walk for most of a minute.
                continue;
            }
            final VillagerBarricade home = this.homes.computeIfAbsent(VillagerBarricade.index(door), ignored -> VillagerBarricade.left(cells, null, view.world(), currentTick,
                this.steps.ledger()));
            if (home.pending != null || currentTick < home.retryTick) {
                return;
            }
            home.opener = view.actorId();
            if (!this.openHome(home, view, currentTick)) {
                this.homes.remove(VillagerBarricade.index(door));
                continue;
            }
            return;
        }
    }

    /**
     * Whether another awake, free resident of the village whose bed lies by a shut door stands nearer
     * that door than this one: the nearest of those who sleep behind it opens it.
     */
    private boolean nearerHousemate(
        final VillagerResidentView view, final VillagerResidentCapture capture, final Set<ActorId> unavailable, final int[] door
    ) {
        final double own = VillagerDoorBarricade.distanceSquared(view, door);
        return capture.residents().stream()
            .filter(other -> !other.actorId().equals(view.actorId()) && other.villageKey().equals(view.villageKey()))
            .filter(other -> other.phase() == VillagerDailyPhase.ACTIVE && other.position() != null && !unavailable.contains(other.actorId()))
            .filter(other -> near(other.resident().owner(), door))
            .anyMatch(other -> VillagerDoorBarricade.distanceSquared(other, door) < own);
    }

    /**
     * Whether a resident should barricade its home before it lies down: on Hard, its house's door
     * cells are still open and it carries a block, so the daily rhythm keeps it out of bed a while
     * (live 2026-10-28: residents put to bed at once, after a restart at night, left their homes
     * open, and miner Mae was killed in hers).
     *
     * @param view a resident
     * @return true when its home still waits for its barricade
     */
    boolean shutsFirst(final VillagerResidentView view) {
        if (view.world().getDifficulty() != Difficulty.HARD || VillagerDoorBarricade.broadDaylight(view.world()) || this.steps.carried(view.actorId()).isEmpty()) {
            return false;
        }
        return this.house(view).flatMap(VillagerDoorBarricade::cells)
            .map(cells -> cells.stream().anyMatch(cell -> VillagerPlanBlocks.gone(
                view.world().getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString())))
            .orElse(false);
    }

    /** @return the surveyed house holding a resident's bed */
    private Optional<SurveyedBuilding> house(final VillagerResidentView view) {
        return this.buildings.surveyed(view.villageKey()).stream()
            .filter(building -> VillagerDoorBarricade.holds(building, view.resident().owner().bedX(), view.resident().owner().bedY(),
                view.resident().owner().bedZ()))
            .findFirst();
    }

    /** @return the index of the door cell a resident's home barricade fills first */
    Optional<String> homeDoor(final VillagerResidentView view) {
        return this.house(view).flatMap(VillagerDoorBarricade::cells).map(cells -> VillagerBarricade.index(cells.getFirst()));
    }

    private void placeAtHome(
        final VillagerBarricade home, final VillagerResidentView view, final VillagerResidentCapture capture, final long currentTick
    ) {
        final Optional<ItemKey> block = this.steps.carried(view.actorId());
        for (int[] cell : home.cells) {
            if (home.placed.containsKey(VillagerBarricade.index(cell))
                || !VillagerPlanBlocks.gone(view.world().getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString())) {
                continue;
            }
            if (block.isEmpty()) {
                // One block still stops a walker, but a home shut with one says so and why (live 2026-11-11: Gemma's
                // doorway held one block all night; she had carried one, as her count in the morning showed).
                if (!home.placed.isEmpty() && !home.reportedShort) {
                    home.reportedShort = true;
                    this.logger.info(view.resident().identityName() + "'s home door at " + VillagerBarricade.index(home.cells.getFirst())
                        + " is shut with one block, not two: it carries no second barricade block"
                        + (home.lastCode == null ? "" : " (Core's last answer there: " + home.lastCode + ")") + ".");
                }
                return;
            }
            if (!this.doorwayClear(home, view, capture, currentTick)) {
                return;
            }
            if (this.steps.submit(home, view, view.world(), cell, WorldActionKind.PLACE_BLOCK, block,
                view.world().getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString(), currentTick)) {
                home.placeWait = 0L;
                home.stepped = null;
            } else {
                // Refused: not asked every ten seconds for a whole night, but twice as long after each further refusal.
                home.retryTick = Math.max(home.retryTick, currentTick + home.nextPlaceWait());
            }
            home.placing = block.orElseThrow().value();
            home.placer = view.actorId();
            return;
        }
    }

    /**
     * Whether no resident's body stands in a home's door cells, so a block can be placed there. The placer's own is first
     * walked one cell further inside, once; another resident's is waited for. Either holds the placement back
     * ({@link #heldBack}). A body Villagers does not know (a player, an animal) is left to Core's refusal.
     */
    private boolean doorwayClear(
        final VillagerBarricade home, final VillagerResidentView view, final VillagerResidentCapture capture, final long currentTick
    ) {
        if (inCells(view, home.cells)) {
            if (this.navigation == null) {
                // No walk can be asked: the placement goes to Core as it did, and its refusal backs off.
                return true;
            }
            final String name = view.resident().identityName();
            if (view.actorId().equals(home.stepped)) {
                // Its walk further inside arrived and it is still in the cells: not walked again at once.
                home.stepped = null;
                this.heldBack(home, name, currentTick, "it still stands in the doorway itself after its step inside");
                return false;
            }
            final Optional<org.bukkit.Location> inside = furtherInside(home, view.world());
            if (inside.isEmpty()) {
                this.heldBack(home, name, currentTick, "it stands in the doorway itself, and the survey of its home names no other place to stand");
                return false;
            }
            // The centre of a known indoor cell, arrived at within that cell, as a guest's place is asked.
            final ai.epic.core.api.ApiResult<ai.epic.core.api.navigation.NavigationRequestId> asked = this.navigation.submit(
                VillagerNavigationRequests.indoorGuest(view.actorId(), inside.orElseThrow(), false));
            final Optional<ai.epic.core.api.navigation.NavigationRequestId> walk = asked.value();
            if (walk.isEmpty()) {
                this.heldBack(home, name, currentTick, "it stands in the doorway itself, and its step inside was refused " + asked.code());
                return false;
            }
            this.walkOutcomes.watch(walk.orElseThrow());
            home.stepping = walk.orElseThrow();
            home.stepper = view.actorId();
            home.steppingTick = currentTick;
            this.logger.info(view.resident().identityName() + " stands in the doorway it is to barricade at "
                + VillagerBarricade.index(home.cells.getFirst()) + ": it first steps inside to " + inside.orElseThrow().getBlockX() + ","
                + inside.orElseThrow().getBlockY() + "," + inside.orElseThrow().getBlockZ() + " (request " + walk.orElseThrow().value() + ").");
            return false;
        }
        final Optional<VillagerResidentView> other = capture.residents().stream()
            .filter(resident -> !resident.actorId().equals(view.actorId()) && view.world().equals(resident.world()) && inCells(resident, home.cells))
            .findFirst();
        if (other.isPresent()) {
            this.heldBack(home, view.resident().identityName(), currentTick, other.orElseThrow().resident().identityName() + " stands in the doorway");
            return false;
        }
        return true;
    }

    /** Ends a placer's walk out of its doorway: arrived, the placement follows at the next look; failed or overdue, it is held back. */
    private void steppedInside(final VillagerBarricade home, final VillagerResidentCapture capture, final long currentTick) {
        final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walkOutcomes.outcome(home.stepping);
        if (outcome.isEmpty() && currentTick < home.steppingTick + VillagerDoorBarricade.STEP_INSIDE_TIMEOUT_TICKS) {
            return;
        }
        if (outcome.isEmpty()) {
            this.navigation.cancel(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, home.stepper, home.stepping);
        }
        this.walkOutcomes.forget(home.stepping);
        final boolean arrived = outcome.filter(VillagerNavigationOutcomes.Outcome::arrived).isPresent();
        home.stepped = arrived ? home.stepper : null;
        if (!arrived) {
            this.heldBack(home, capture.byActor(home.stepper).map(view -> view.resident().identityName()).orElse(home.stepper.toString()),
                currentTick, "its step inside from the doorway " + outcome.map(ended -> "ended " + ended.code()).orElse("took too long"));
        }
        home.stepping = null;
    }

    /**
     * Holds a blocked placement back, twice as long each time ({@link VillagerBarricade#nextPlaceWait}), and says what
     * blocks it once a reason.
     */
    private void heldBack(final VillagerBarricade home, final String name, final long currentTick, final String reason) {
        home.retryTick = currentTick + home.nextPlaceWait();
        if (!reason.equals(home.blockedSaid)) {
            home.blockedSaid = reason;
            this.logger.info(name + " waits to barricade the door at "
                + VillagerBarricade.index(home.cells.getFirst()) + ": " + reason + ".");
        }
    }

    /**
     * Whether a resident's body box reaches into a door's two cells, as Core reads a body in a cell it is to place a block
     * in: a body {@link #BODY_HALF_WIDTH} to each side of its position and {@link #BODY_HEIGHT} high.
     */
    static boolean inCells(final VillagerResidentView view, final List<int[]> cells) {
        final org.bukkit.Location at = view.position();
        final int[] cell = cells.getFirst();
        return at != null && Math.abs(at.getX() - (cell[0] + 0.5D)) < 0.5D + BODY_HALF_WIDTH
            && Math.abs(at.getZ() - (cell[2] + 0.5D)) < 0.5D + BODY_HALF_WIDTH
            && at.getY() < cell[1] + cells.size() && at.getY() + BODY_HEIGHT > cell[1];
    }

    /** A resident's body, as wide and high as a player's. */
    static final double BODY_HALF_WIDTH = 0.3D;
    static final double BODY_HEIGHT = 1.8D;

    /**
     * Where a placer standing in its doorway steps to: the standing cell Core's survey names inside the house nearest the
     * door's cells and not in their column, the door's own post stances and the building's interior stances alike.
     */
    private static Optional<org.bukkit.Location> furtherInside(final VillagerBarricade home, final World world) {
        final int[] cell = home.cells.getFirst();
        return java.util.stream.Stream.concat(postStances(home).stream(), home.building.stances().stream())
            .filter(stance -> (int) Math.floor(stance.x()) != cell[0] || (int) Math.floor(stance.z()) != cell[2])
            .min(java.util.Comparator.comparingDouble(stance -> square(stance.x() - cell[0] - 0.5D) + square(stance.y() - cell[1])
                + square(stance.z() - cell[2] - 0.5D)))
            .map(stance -> new org.bukkit.Location(world, stance.x(), stance.y(), stance.z()));
    }

    /** The standing cells the survey names by a house's hand-openable doors, the cells a barricade fills among them. */
    private static List<ai.epic.core.api.WorldPosition> postStances(final VillagerBarricade home) {
        return home.building.doorways().stream().filter(ai.epic.core.api.world.SurveyedDoorway::handOpenable)
            .flatMap(doorway -> doorway.postStances().stream()).toList();
    }

    private static double square(final double value) {
        return value * value;
    }

    /** @return whether a block this house placed is still to be broken */
    boolean openHome(final VillagerBarricade home, final VillagerResidentView view, final long currentTick) {
        for (int[] cell : home.cells) {
            final String placed = home.placed.get(VillagerBarricade.index(cell));
            if (placed == null) {
                continue;
            }
            final String now = view.world().getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString();
            if (!VillagerBarricade.stillPlaced(placed, now)) {
                home.placed.remove(VillagerBarricade.index(cell));
                continue;
            }
            // Core breaks only the block it is told stands there: dirt grown over is broken as the grass it now is.
            this.steps.submit(home, view, view.world(), cell, WorldActionKind.BREAK_BLOCK, Optional.empty(), now, currentTick);
            return true;
        }
        return false;
    }
}
