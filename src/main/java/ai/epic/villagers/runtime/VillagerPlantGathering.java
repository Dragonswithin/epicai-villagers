package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.data.Ageable;

/**
 * Has residents gather from the plants around their village with an empty hand: ripe sweet berry
 * bushes picked for food (farm the berry bushes by picking the berries), and grass
 * broken for the wheat seeds it drops by whoever farms the village, its stand-in farmer included,
 * while it carries less seed than a farmer needs or than its village's field has cells waiting for
 * seed, up to {@link #SEED_MOST} ({@link #seedFor}) (a farmer fetches the seeds it
 * needs itself; 2026-11-12: "A farmer breaks grass near the village until it has seed for a plot;
 * slower to the first bread, nothing given"; before that only a crop farmer with no seed at all
 * gathered, so a village without one never got its first seed). Grass is looked for out to
 * {@link #FAR_RADIUS_BLOCKS} when none stands nearer, as bushes are, and a farmer short of seed for field cells its
 * village already has, with grass known, is named in {@link #seedFirst} so the host gives it no plot to build
 * meanwhile (live 2026-11-12: a farmer building a plot step after step was never free at a seed check and starved
 * beside a field of bare dirt); a village with such a field and no grass in reach says so once.
 * Dead bushes are broken for their sticks, and cobwebs cut with a sword for their string, by the one resident the host
 * names ({@link #gatherFor}: for a fisher whose rod waits on them; the maintainer, 2026-11-14), near its village's height as grass
 * is; a guard off duty may cut a web with its sword. One instance gathers one {@link Plant}.
 *
 * <p>Every {@link #REFRESH_TICKS} a village's plants are read again: every column within
 * {@link #RADIUS_BLOCKS} of its center, in loaded chunks only, whose ground ({@code MOTION_BLOCKING},
 * which neither a bush nor grass blocks) carries one of the plant's blocks ({@link Plants}), and the
 * village's planted cells beyond that radius are added (its berry rows, from
 * {@link VillagerFarmBuilding#berryRows}). A village whose hungry resident finds no ripe bush among
 * those has its bushes out to {@link #FAR_RADIUS_BLOCKS} read as well, at most every
 * {@link #FAR_REFRESH_TICKS}. The live host pages that distant search between work passes through
 * {@link VillagerFarPlantSurvey}. Only a completed survey is considered and the chosen plant must still be ready. Every
 * {@link #CHECK_PERIOD_TICKS} each village whose alarm is down and has no gathering under way gives
 * its ready plant nearest a gatherer ({@link #way}: a block of height counts four across) to that gatherer: an awake, free resident off duty, never a
 * guard, that {@link Plant#BERRIES} wants food (less than {@link VillagerNeedsPolicy#FOOD_WANTED},
 * a crop farmer first) or {@link Plant#SEED_GRASS} farms its village
 * ({@code VillagerFarmWorkCoordinator.farms}) and carries fewer than {@link VillagerNeedsPolicy#SEEDS_NEEDED} of
 * {@link VillagerNeedsPolicy#SEEDS}; a stand-in farmer's need for seed is reported by {@link #wishes}. It uses the bush ({@code USE_BLOCK}, Core API 2.101: a ripe bush
 * drops its berries and falls back to age 1) or breaks the grass ({@code BREAK_BLOCK}) through Core
 * with approach, its patrol or feature visit ended first ({@code release}); what drops is wished
 * for, so {@link VillagerGleaning} picks it up. A berry harvest refused for player placement
 * is shared with the field owner's unattended growth protection. Picking berries leaves the same bush standing. A plant whose gathering is refused or fails waits
 * {@link #SKIP_TICKS} (a refusal for Core's pause or a suspended body pauses all of this owner's gathering for
 * {@link #PRESSURE_PAUSE_TICKS} instead), except a first {@code actor_navigation_active} refusal: the released patrol or
 * visit is still stopping in Core, so the gatherer stays claimed (counted in {@link #activeActorIds},
 * so no other owner drives it again) for up to {@link #CLAIM_TICKS} and tries the same plant at the
 * next check (live 2026-11-06: released gatherers were walked off again each pass, and Core refused
 * 1,178 gatherings a day). An alarm in the village cancels its gathering under way
 * ({@code WorldActionService.cancel}, Core API 2.102). Each one is logged.
 * The server-thread hay pickup reservation releases on exact terminal status, including during an alarm.
 * A definite reach or route refusal gives the same break and bale one settling interval and retry.
 * A bale cut through an alarm is reserved for its original gatherer until that gatherer can safely resume.</p>
 *
 * <p>A gathering is a single Core world action, so no further step ever follows one, and a new one
 * is admitted only for a resident outside {@code busy}. The host may {@link #preempt} a gatherer
 * that another owner, such as a conversation hold, now has: its claim is dropped and its action is
 * cancelled ({@code WorldActionService.cancel}), ending the gathering at once, unless Core reported
 * its end already or answers a state that is not yet an end (a warning names it), in which case the gatherer stays in
 * {@link #activeActorIds} until the original action ends. After {@link #STEP_TIMEOUT_TICKS},
 * the coordinator asks Core to cancel and keeps the request reserved if Core is still settling it. Either way
 * the plant is not skipped. Server-thread only.</p>
 */
public final class VillagerPlantGathering {
    static final long CHECK_PERIOD_TICKS = 100L;
    static final long REFRESH_TICKS = 1_200L;
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    static final long SKIP_TICKS = 2_400L;
    /**
     * How long this owner asks no gathering at all after Core refused one for its pause under server pressure or a
     * suspended body: half a minute. Such a refusal is about the server, not the plant, and the next plant was asked at
     * once (live 2026-12-04 on the test server: 53 hay bale and 47 berry refusals in two bursts of ten minutes).
     */
    static final long PRESSURE_PAUSE_TICKS = 600L;
    /** How long a released gatherer stays claimed while Core stops what drove it. */
    static final long CLAIM_TICKS = 400L;
    /** Core's refusal while another request still drives the actor. */
    static final String NAVIGATION_ACTIVE = "actor_navigation_active";
    static final int RADIUS_BLOCKS = 48;
    /** The most seed a farmer gathers for an unplanted field at a time. */
    static final int SEED_MOST = 16;
    /** How far out bushes are looked for when a hungry village has no ripe one nearer, and how seldom, in blocks and ticks. */
    static final int FAR_RADIUS_BLOCKS = 96;
    /** What a block of height between a gatherer and a plant counts in the choice of the nearest, in blocks across. */
    static final double CLIMB_WEIGHT = 4.0D;
    /** How far above or below its village's middle grass is broken for seed: the reach of a farm plot's siting. */
    static final int SEED_CLIMB_BLOCKS = ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB;
    static final long FAR_REFRESH_TICKS = 6_000L;
    static final String BUSH = "minecraft:sweet_berry_bush";
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);

    /** What one instance gathers. */
    public enum Plant {
        /** Ripe sweet berry bushes, used for their berries. */
        BERRIES(Set.of(BUSH), WorldActionKind.USE_BLOCK, ActorCapability.BLOCK_USE, "villagers_berries", "picks the berry bush"),
        /** Short grass and ferns, broken for the wheat seeds they drop; the two-cell tall kinds are left. */
        SEED_GRASS(Set.of("minecraft:short_grass", "minecraft:fern"),
            WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING, "villagers_seeds", "breaks grass for seeds"),
        /**
         * Dead bushes, broken by hand for the sticks they drop, for a fisher's rod (sticks "from planks
         * and from dead bushes"). Gathered only by the resident {@link #gatherFor} names.
         */
        DEAD_BUSH(Set.of("minecraft:dead_bush"), WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING, "villagers_sticks",
            "breaks a dead bush for sticks"),
        /**
         * Cobwebs, cut with a sword for the string they drop, for a fisher's rod (string by "Gather it and
         * trade", cobwebs among it). Only a sword drops string from a web; shears drop the web itself. Gathered only by the
         * resident {@link #gatherFor} names, a guard off duty among them, with its sword in hand.
         */
        COBWEB(Set.of("minecraft:cobweb"), WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING, "villagers_string",
            "cuts a cobweb for string"),
        /** Village hay is broken under the natural-block check and collected by its exact break receipt. */
        HAY(Set.of("minecraft:hay_block"), WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING,
            "villagers_hay", "collects a hay bale"),
        /**
         * Wild flowers, picked by hand for the dye a crafter makes of them (in the question dialog: dyes
         * "Vanilla way", from picked flowers). Gathered only by the resident {@link #gatherFor} names, outside its village's
         * houses ({@link #outside}).
         */
        FLOWER(ai.epic.villagers.role.VillagerRecipeBook.DYE_FLOWERS.stream().map(flower -> "minecraft:" + flower)
            .collect(java.util.stream.Collectors.toUnmodifiableSet()), WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING,
            "villagers_flowers", "picks a flower for dye"),
        /**
         * Vines, cut with shears in hand, the only tool that makes a vine drop itself (vines "Vanilla way",
         * cut with shears). Gathered only by the resident {@link #gatherFor} names, carrying shears, from vines hanging one to
         * three blocks over the ground ({@link #vines}).
         */
        VINE(Set.of("minecraft:vine"), WorldActionKind.BREAK_BLOCK, ActorCapability.BLOCK_BREAKING, "villagers_vines",
            "cuts a vine with shears");

        private final Set<String> blocks;
        private final WorldActionKind action;
        private final ActorCapability capability;
        private final String purpose;
        private final String verb;

        Plant(final Set<String> blocks, final WorldActionKind action, final ActorCapability capability, final String purpose,
              final String verb) {
            this.blocks = blocks;
            this.action = action;
            this.capability = capability;
            this.purpose = purpose;
            this.verb = verb;
        }

        /** @return the block keys it gathers from */
        public Set<String> blocks() {
            return this.blocks;
        }
    }

    /**
     * One plant cell.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param block its block key
     */
    public record Spot(int x, int y, int z, String block) {
    }

    /** Finds a village's plants and reads whether one is ready, replaceable in tests. */
    public interface Plants {
        /** @return the plant cells within the radius, in loaded chunks */
        List<Spot> find(World world, Location center, int radius, Set<String> blocks);

        /** @return whether the cell still holds the plant, ready (a bush at age 2 or 3) */
        boolean ready(World world, Spot spot);
    }

    /** Pending pickup of the single item produced by a completed hay break. */
    private static final long HAY_SETTLE_TICKS = 20L;

    /** The exact native bale and its current request or scheduled, single retry. */
    private record HayPickup(ActorId actor, VillagerBreakYield yield, UUID request, long retryAt, boolean retried) { }

    private final Map<String,HayPickup> hayPickups=new HashMap<>();

    /** Completed cut waiting through an interruption; it reserves the village's next hay order, not the actor. */
    private record DeferredHay(ActorId actor, VillagerBreakYield yield, long expiresAt) { }

    private final Map<String, DeferredHay> deferredHay = new HashMap<>();

    /** Who gathers dead bushes for sticks: the fisher whose rod waits on them ({@link #gatherFor}). */
    private java.util.function.Predicate<VillagerResidentView> gatherer = view -> false;
    /** Farmers that gather seed before a plot is built, as of the last check ({@link #seedFirst}). */
    private final Set<ActorId> seedFirst = new java.util.HashSet<>();
    /** Villages that said they have no grass to break for the seed their field waits for. */
    private final Set<String> noGrassSaid = new java.util.HashSet<>();
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final Plant plant;
    private final Plants plants;
    private final java.util.function.Function<String, List<Spot>> planted;
    private final Consumer<ActorId> release;
    private java.util.function.Predicate<ActorId> navigating = ignored -> false;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, List<Spot>> known = new HashMap<>();
    private final Map<String, Long> readTick = new HashMap<>();
    private java.util.function.BiConsumer<String, VillagerFarmCell> playerPlant = (village, soil) -> { };
    private final Map<String, Long> skipUntil = new HashMap<>();
    /** No gathering is asked before this tick: Core last refused one for server pressure ({@link #PRESSURE_PAUSE_TICKS}). */
    private long pressurePausedUntil = Long.MIN_VALUE;
    private final Map<String, Pick> picks = new HashMap<>();
    /** Released gatherers Core refused once, by village, until their claim ends. */
    private final Map<String, Claim> claims = new HashMap<>();
    /** Each village's bushes beyond {@link #RADIUS_BLOCKS}, read only when it had no ripe one nearer, and when. */
    private final Map<String, FarSight> knownFar = new HashMap<>();
    private VillagerFarPlantSurvey farSurvey;

    /** A full adopted survey is valid only for the original world and horizontal village center. */
    private record FarSight(World world, int x, int z, long tick, List<Spot> plants) {
        boolean current(VillagerResidentCapture.Village village, long now) {
            return world == village.world() && x == village.center().getBlockX() && z == village.center().getBlockZ()
                && now >= tick && now - tick < FAR_REFRESH_TICKS;
        }
    }
    /** Each village's stand-in farmer as the last complete capture showed it, for {@link #wishes}. */
    private Set<ActorId> standIns = Set.of();
    /** How much seed each farmer should carry, as the last complete capture showed it, for {@link #wishes}. */
    private final Map<ActorId, Integer> farmerSeed = new HashMap<>();
    private java.util.function.ToIntFunction<VillagerResidentView> unplanted = view -> 0;
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions, for the empty-hand use
     * @param inventory Core inventory, for what a gatherer carries
     * @param capabilities Core capabilities, for whether the plant's action is available
     * @param outcomes world-action ends learned from Core events
     * @param plant what it gathers
     * @param plants the plant reader
     * @param planted a village's planted cells beyond the radius, such as its berry rows
     * @param release ends a picker's patrol or feature visit before its walk
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerPlantGathering(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final Plant plant,
        final Plants plants,
        final java.util.function.Function<String, List<Spot>> planted,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.plant = Objects.requireNonNull(plant, "plant");
        this.plants = Objects.requireNonNull(plants, "plants");
        this.planted = Objects.requireNonNull(planted, "planted");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Reads one half-open range of the original X-major column enumeration without loading chunks. */
    static void readColumns(World world, int centerX, int centerZ, int radius, int start, int end,
                            Set<String> blocks, List<Spot> found) {
        final int width = radius * 2 + 1;
        for (int i = start; i < end; i++) {
            final int dx = i / width - radius;
            final int dz = i % width - radius;
            final int x = centerX + dx;
            final int z = centerZ + dz;
            if (dx * dx + dz * dz > radius * radius || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
            final int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING) + 1;
            final String block = world.getBlockAt(x, y, z).getType().getKey().toString();
            if (blocks.contains(block)) found.add(new Spot(x, y, z, block));
        }
    }

    /** The live host supplies the one shared budget for all four kinds of distant plants. */
    void farSurvey(VillagerFarPlantSurvey survey) {
        this.farSurvey = Objects.requireNonNull(survey);
    }

    /**
     * The reader for vines: a vine hangs beside a trunk or a wall, under leaves the top-of-column read sees instead, so
     * each column is read one to three blocks over its ground ({@code MOTION_BLOCKING_NO_LEAVES}), within a cutter's reach.
     *
     * @return the production reader over Paper's heightmap and blocks in loaded chunks
     */
    public static Plants vines() {
        return new Plants() {
            @Override
            public List<Spot> find(final World world, final Location center, final int radius, final Set<String> blocks) {
                final List<Spot> found = new ArrayList<>();
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        final int x = center.getBlockX() + dx;
                        final int z = center.getBlockZ() + dz;
                        if (dx * dx + dz * dz > radius * radius || !world.isChunkLoaded(x >> 4, z >> 4)) {
                            continue;
                        }
                        final int ground = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                        for (int y = ground + 1; y <= ground + 3; y++) {
                            final String block = world.getBlockAt(x, y, z).getType().getKey().toString();
                            if (blocks.contains(block)) {
                                found.add(new Spot(x, y, z, block));
                                break;
                            }
                        }
                    }
                }
                return found;
            }

            @Override
            public boolean ready(final World world, final Spot spot) {
                return world.isChunkLoaded(spot.x() >> 4, spot.z() >> 4)
                    && spot.block().equals(world.getBlockAt(spot.x(), spot.y(), spot.z()).getType().getKey().toString());
            }
        };
    }

    /**
     * A reader that leaves out the plants within some blocks of the village's centre, among its houses and gardens: a
     * flower or vine there may be what a house was built with, and taken it would become a repair.
     *
     * @param base the reader
     * @param blocks how far from the centre a plant must stand
     * @return the reader
     */
    public static Plants outside(final Plants base, final int blocks) {
        return new Plants() {
            @Override
            public List<Spot> find(final World world, final Location center, final int radius, final Set<String> wanted) {
                return base.find(world, center, radius, wanted).stream()
                    .filter(spot -> Math.hypot(spot.x() - center.getX(), spot.z() - center.getZ()) > blocks).toList();
            }

            @Override
            public boolean ready(final World world, final Spot spot) {
                return base.ready(world, spot);
            }
        };
    }

    /** @return the production reader over Paper's heightmap and blocks in loaded chunks */
    public static Plants paper() {
        return new Plants() {
            @Override
            public List<Spot> find(final World world, final Location center, final int radius, final Set<String> blocks) {
                final List<Spot> found = new ArrayList<>();
                final int width = radius * 2 + 1;
                readColumns(world, center.getBlockX(), center.getBlockZ(), radius, 0, width * width, blocks, found);
                return found;
            }

            @Override
            public boolean ready(final World world, final Spot spot) {
                if (!world.isChunkLoaded(spot.x() >> 4, spot.z() >> 4)) {
                    return false;
                }
                final org.bukkit.block.Block block = world.getBlockAt(spot.x(), spot.y(), spot.z());
                return spot.block().equals(block.getType().getKey().toString())
                    && (!BUSH.equals(spot.block()) || block.getBlockData() instanceof Ageable bush && bush.getAge() >= 2);
            }
        };
    }

    /**
     * Ends finished gatherings and, once a check is due, starts each village's next one.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents other owners drive now, not counting this gathering's own
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        for (var entry : Map.copyOf(this.hayPickups).entrySet()) {
            final String village = entry.getKey();
            final HayPickup pickup = entry.getValue();
            if (pickup.retryAt() != 0) {
                if (alarmed.contains(village) || busy.contains(pickup.actor())
                    || capture.byActor(pickup.actor()).filter(view -> view.villageKey().equals(village)).isEmpty()) {
                    this.hayPickups.remove(village);
                } else if (currentTick >= pickup.retryAt()) {
                    this.hayPickups.remove(village);
                    this.startHayPickup(village, pickup.actor(), pickup.yield(), true);
                }
                continue;
            }
            final var result = this.inventory.pickupStatus(new ai.epic.core.api.inventory.PickupRequestId(pickup.request()));
            final var status = result.value().filter(value -> value.actorId().equals(pickup.actor())
                && value.requestId().value().equals(pickup.request()));
            if (status.filter(value -> value.state() == ai.epic.core.api.inventory.PickupState.FAILED
                && (value.detailCode().equals("item_out_of_reach")
                    || value.detailCode().startsWith("approach_failed_no_route"))).isPresent()
                && !pickup.retried() && !alarmed.contains(village) && !busy.contains(pickup.actor())) {
                this.hayPickups.put(village, new HayPickup(pickup.actor(), pickup.yield(), pickup.request(),
                    currentTick + HAY_SETTLE_TICKS, true));
            } else if (result.outcome() == ai.epic.core.api.ApiOutcome.NOT_FOUND || status.filter(value -> switch (value.state()) {
                case COMPLETED, CANCELLED, FAILED -> true;
                default -> false;
            }).isPresent() || alarmed.contains(village) && VillagerCoreCancels.pickup(this.inventory, pickup.request())) {
                this.hayPickups.remove(village);
            }
        }
        for (var entry : Map.copyOf(this.deferredHay).entrySet()) {
            final String village = entry.getKey();
            final DeferredHay bale = entry.getValue();
            if (currentTick >= bale.expiresAt()) {
                this.deferredHay.remove(village);
            } else if (!alarmed.contains(village) && !busy.contains(bale.actor())
                && capture.byActor(bale.actor()).filter(view -> view.villageKey().equals(village)
                    && view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null).isPresent()) {
                this.deferredHay.remove(village);
                this.startHayPickup(village, bale.actor(), bale.yield(), false);
            }
        }
        for (Map.Entry<String, Pick> entry : Map.copyOf(this.picks).entrySet()) {
            final String village = entry.getKey();
            final Pick pick = entry.getValue();
            final boolean alarm = alarmed.contains(village);
            if (alarm && this.plant != Plant.HAY && !pick.preempted()) {
                this.cancel(village, pick);
            } else {
                final boolean hayAlarm = alarm && this.plant == Plant.HAY;
                if (hayAlarm && !pick.preempted()) this.picks.put(village, pick.preempt());
                this.end(village, pick, currentTick, hayAlarm);
            }
        }
        if (this.plant == Plant.SEED_GRASS) {
            this.farmerSeed.clear();
            capture.residents().stream().filter(view -> VillagerFarmWorkCoordinator.farms(view, capture))
                .forEach(view -> this.farmerSeed.put(view.actorId(), this.seedWanted(view)));
            this.standIns = capture.residents().stream().filter(view -> VillagerFarmWorkCoordinator.standInFarmer(view, capture))
                .map(VillagerResidentView::actorId).collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        this.skipUntil.values().removeIf(until -> until <= currentTick);
        this.claims.values().removeIf(claim -> claim.until() <= currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (alarmed.contains(key) || this.picks.containsKey(key) || this.hayPickups.containsKey(key) || this.deferredHay.containsKey(key)) {
                continue;
            }
            if (this.plant==Plant.HAY && capture.residents().stream()
                .noneMatch(view -> view.villageKey().equals(key) && this.gatherer.test(view))) continue;
            if (currentTick >= this.readTick.getOrDefault(key, Long.MIN_VALUE) + REFRESH_TICKS
                || this.readTick.getOrDefault(key, Long.MIN_VALUE) > currentTick) {
                final List<Spot> found = new ArrayList<>(this.plants.find(village.world(), village.center(), RADIUS_BLOCKS, this.plant.blocks));
                this.planted.apply(key).stream().filter(spot -> this.plant.blocks.contains(spot.block())).forEach(found::add);
                this.known.put(key, found);
                this.readTick.put(key, currentTick);
            }
            final Claim claim = this.claims.get(key);
            if (this.plant == Plant.SEED_GRASS) {
                this.noteSeedFirst(key, village, capture, currentTick);
            }
            final List<VillagerResidentView> pickers = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
                .filter(view -> claim == null || claim.picker().equals(view.actorId()))
                .filter(view -> view.position() != null && !busy.contains(view.actorId()))
                // A guard picks and breaks nothing, but cuts a cobweb with its sword off duty.
                .filter(view -> (this.plant == Plant.COBWEB || !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                    && this.canUse(view.actorId()))
                .filter(view -> this.wants(view, capture))
                .sorted(Comparator.comparing((VillagerResidentView view) ->
                    VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) ? 0 : 1))
                .toList();
            if (pickers.isEmpty()) {
                continue;
            }
            final VillagerResidentView picker = pickers.getFirst();
            Optional<Spot> plant = this.nearest(claim != null ? List.of(claim.plant()) : this.known.getOrDefault(key, List.of()),
                claim != null, village.world(), picker);
            if (plant.isEmpty() && claim == null) {
                // Hungry and no ripe bush near, or short of seed and no grass near: the plants farther out are read, seldom,
                // and the nearest ready one is taken (Minds, 2026-11-12: berry pickers go farther where bushes are known).
                plant = this.readFar(key, village, currentTick)
                    .flatMap(cells -> this.nearest(cells, false, village.world(), picker));
            }
            plant.ifPresent(cell -> this.pick(key, picker, cell, currentTick));
        }
    }

    /** Empty while the host is still paging; a present empty list means the entire range was searched. */
    private Optional<List<Spot>> readFar(String key, VillagerResidentCapture.Village village, long tick) {
        final FarSight prior = this.knownFar.get(key);
        if (prior != null && prior.current(village, tick)) return Optional.of(prior.plants());
        final Optional<List<Spot>> surveyed = this.farSurvey == null
            ? Optional.of(this.plants.find(village.world(), village.center(), FAR_RADIUS_BLOCKS, this.plant.blocks))
            : this.farSurvey.request(this.plant, village, tick);
        if (surveyed.isEmpty()) return Optional.empty();
        final var near = new java.util.HashSet<>(this.known.getOrDefault(key, List.of()));
        final List<Spot> distant = surveyed.get().stream().filter(spot -> !near.contains(spot)).toList();
        this.knownFar.put(key, new FarSight(village.world(), village.center().getBlockX(), village.center().getBlockZ(), tick, distant));
        return Optional.of(distant);
    }

    /**
     * Notes which of a village's farmers gather seed before anything is built: those short of seed while the village's
     * field has cells waiting for it and grass is known to break ({@link #seedFirst}); a village with such a field and
     * no grass within {@link #FAR_RADIUS_BLOCKS} says so, once for as long as that holds.
     */
    private void noteSeedFirst(final String key, final VillagerResidentCapture.Village village, final VillagerResidentCapture capture, final long currentTick) {
        final List<VillagerResidentView> short_ = capture.residents().stream()
            .filter(view -> view.villageKey().equals(key) && this.unplanted.applyAsInt(view) > 0 && this.wants(view, capture)).toList();
        final Set<ActorId> stillShort = short_.stream().map(VillagerResidentView::actorId)
            .collect(java.util.stream.Collectors.toSet());
        this.seedFirst.removeIf(actorId -> !stillShort.contains(actorId)
            && capture.byActor(actorId).map(view -> view.villageKey().equals(key)).orElse(true));
        if (short_.isEmpty()) {
            this.noGrassSaid.remove(key);
            return;
        }
        final java.util.function.Predicate<Spot> ready = cell -> !this.skipUntil.containsKey(spot(cell)) && this.plants.ready(village.world(), cell);
        boolean grass = this.known.getOrDefault(key, List.of()).stream().anyMatch(ready);
        if (!grass) {
            final var distant = this.readFar(key, village, currentTick);
            if (distant.isEmpty()) return;
            grass = distant.get().stream().anyMatch(ready);
        }
        if (grass) {
            this.noGrassSaid.remove(key);
            short_.forEach(view -> this.seedFirst.add(view.actorId()));
        } else {
            this.seedFirst.removeAll(stillShort);
            if (!this.noGrassSaid.add(key)) return;
            this.logger.info("Village " + key + " has field cells waiting for seed and " + short_.getFirst().resident().identityName()
                + " is short of it, but no short grass or fern stands within " + FAR_RADIUS_BLOCKS + " blocks in loaded chunks to break for seed.");
        }
    }

    /**
     * @return farmers that gather seed before a plot is built or watered: short of seed for field cells their village
     *     already has, with grass to break known, as of the last check; empty for the berry instance
     */
    public Set<ActorId> seedFirst() {
        return Set.copyOf(this.seedFirst);
    }

    /**
     * @return the ready plant among the cells nearest a gatherer by {@link #way}, leaving out the skipped ones unless
     *     it is claimed
     */
    private Optional<Spot> nearest(final List<Spot> cells, final boolean claimed, final World world, final VillagerResidentView picker) {
        return cells.stream().filter(cell -> claimed || !this.skipUntil.containsKey(spot(cell)))
            // Every plant is gathered only near the village's own height: no gathering is worth a climb (live 2026-11-13: a
            // hill village's farmer was shot forty-four blocks down its slope, where grass had led her; berries kept no such
            // bound until Georgia's drowning on a stroll at Stonewatch had every walking owner checked, 2026-11-15).
            .filter(cell -> Math.abs(cell.y() - picker.villageCenter().getBlockY()) <= SEED_CLIMB_BLOCKS)
            .filter(cell -> this.plants.ready(world, cell))
            .min(Comparator.comparingDouble(cell -> way(picker.position(), cell)));
    }

    /**
     * How far a plant is from where a gatherer stands, a block of height counting {@link #CLIMB_WEIGHT} across: a
     * walk on the level costs a body no food and a climb a jump a block (Minds, 2026-11-13: a hill village's
     * farmer broke grass up to sixty blocks above its plot and starved on the climbs).
     *
     * @param from where the gatherer stands
     * @param plant the plant
     * @return blocks across plus the weighted blocks up or down
     */
    static double way(final Location from, final Spot plant) {
        return Math.hypot(plant.x() + 0.5D - from.getX(), plant.z() + 0.5D - from.getZ())
            + CLIMB_WEIGHT * Math.abs(plant.y() - from.getY());
    }

    /** @return gatherers whose action runs in Core, and released gatherers still claimed */
    public Set<ActorId> activeActorIds() {
        return java.util.stream.Stream.of(this.picks.values().stream().map(Pick::picker),
            this.claims.values().stream().map(Claim::picker),this.hayPickups.values().stream().map(HayPickup::actor))
            .flatMap(stream -> stream).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * @return gatherers a neighbour's trade may take from their gathering now ({@code VillagerNeighbourTrades}):
     *     those walking to or using a plant, or claimed for the next try, and not those whose cut-short
     *     step Core still finishes
     */
    public Set<ActorId> interruptibleActorIds() {
        return java.util.stream.Stream.concat(
            this.picks.values().stream().filter(pick -> !pick.preempted()).map(Pick::picker), this.claims.values().stream().map(Claim::picker)
        ).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a resident's gathering because another owner, such as a conversation hold, now has it.
     * A released gatherer's claim is dropped; a gathering under way is cancelled in Core and ends
     * now, or, when Core already commits it or reported its end, is left to finish and then ends
     * with nothing more submitted. The plant is not skipped. One line is logged.
     *
     * @param actorId the resident
     * @param currentTick server tick
     * @return true when a gathering or claim was ended or set to end; false when the resident had
     *     none, or its gathering was already set to end
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        this.hayPickups.entrySet().removeIf(entry -> entry.getValue().actor().equals(actorId)
            && (entry.getValue().retryAt() != 0 || VillagerCoreCancels.pickup(this.inventory, entry.getValue().request())));
        final boolean claimed = this.claims.values().removeIf(claim -> claim.picker().equals(actorId));
        final Optional<Map.Entry<String, Pick>> found = this.picks.entrySet().stream()
            .filter(entry -> entry.getValue().picker().equals(actorId) && !entry.getValue().preempted())
            .findFirst();
        if (found.isEmpty()) {
            if (claimed) {
                this.logger.info("Gathering claim on " + actorId + " cut short: another owner has the gatherer.");
            }
            return claimed;
        }
        final String key = found.orElseThrow().getKey();
        final Pick pick = found.orElseThrow().getValue();
        final boolean ended = this.outcomes.outcome(pick.request()).isPresent();
        final ApiResult<WorldActionStatus> cancelled = ended
            ? null : this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(pick.request()));
        final boolean finishing = ended || finishing(cancelled);
        if (cancelled != null && finishing) {
            // Live 2026-11-11 with Core 2.104: holds on gatherers stayed pending for seconds where the day before
            // they took effect within one; the state Core answered is logged whatever the activity switch says.
            this.logger.warning("Gathering at " + spot(pick.bush()) + " by " + actorId + " was not stopped by its cancel: Core answered "
                + cancelled.outcome() + " " + cancelled.code() + " with state "
                + cancelled.value().map(status -> status.state().name()).orElse("none") + "; waiting for its end.");
        }
        if (finishing) {
            this.picks.put(key, pick.preempt());
        } else {
            this.outcomes.forget(pick.request());
            this.picks.remove(key);
        }
        this.logger.info("Gathering at " + spot(pick.bush()) + " cut short: another owner has the gatherer"
            + (finishing ? "; Core finishes the step it already commits." : "."));
        return true;
    }

    /** Whether a cancel left the action running: Core reports a state that is not yet an end. */
    private static boolean finishing(final ApiResult<WorldActionStatus> cancelled) {
        return cancelled.value().map(status -> status.state() != WorldActionState.FAILED
            && status.state() != WorldActionState.COMPLETED && status.state() != WorldActionState.REVIEW_REQUIRED).orElse(false);
    }

    /** Reads the accepted block action for a village on the server thread. */
    Optional<UUID> activeBreak(String village) {
        return Optional.ofNullable(this.picks.get(village)).map(Pick::request);
    }

    /** Reads the accepted hay pickup for a village on the server thread. */
    Optional<UUID> activeHayPickup(String village) {
        return Optional.ofNullable(this.hayPickups.get(village)).map(HayPickup::request);
    }

    /** Forgets every village's plants and gatherings; one already submitted finishes in Core. */
    public void stop() {
        this.hayPickups.values().stream().filter(pickup -> pickup.retryAt() == 0)
            .forEach(pickup -> VillagerCoreCancels.pickup(this.inventory, pickup.request()));
        this.hayPickups.clear();
        this.deferredHay.clear();
        this.picks.values().forEach(pick -> this.outcomes.forget(pick.request()));
        this.picks.clear();
        this.claims.clear();
        this.known.clear();
        this.readTick.clear();
        this.knownFar.clear();
        this.skipUntil.clear();
        this.seedFirst.clear();
        this.noGrassSaid.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** The first available sword by material key, read again when selecting a tool. */
    private Optional<ai.epic.core.api.inventory.ItemKey> sword(final ActorId actorId) {
        return this.inventory.aggregateCounts(actorId).value().orElse(Map.of()).entrySet().stream()
            .filter(entry -> entry.getValue() > 0 && entry.getKey().value().endsWith("_sword")).map(Map.Entry::getKey)
            .sorted(Comparator.comparing(ai.epic.core.api.inventory.ItemKey::value)).findFirst();
    }

    private Optional<ai.epic.core.api.inventory.ItemKey> shears(final ActorId actorId) {
        final ai.epic.core.api.inventory.ItemKey shears = new ai.epic.core.api.inventory.ItemKey("minecraft:shears");
        return this.inventory.aggregateCounts(actorId).value().orElse(Map.of()).getOrDefault(shears, 0) > 0
            ? Optional.of(shears) : Optional.empty();
    }

    /** Shares berries refused for player placement with the field owner's current-run growth exclusions. */
    void onPlayerPlant(final java.util.function.BiConsumer<String, VillagerFarmCell> playerPlant) {
        this.playerPlant = java.util.Objects.requireNonNull(playerPlant, "playerPlant");
    }

    private void playerPlant(final String village, final UUID world, final Spot plant) {
        if (this.plant == Plant.BERRIES) {
            this.playerPlant.accept(village, new VillagerFarmCell(world, plant.x(), plant.y() - 1, plant.z()));
        }
    }

    /** Checks Core's current route after ordinary roam and patrol release. */
    void navigating(final java.util.function.Predicate<ActorId> navigating) {
        this.navigating = java.util.Objects.requireNonNull(navigating, "navigating");
    }

    private void pick(final String key, final VillagerResidentView picker, final Spot cell, final long currentTick) {
        // A cobweb is cut with a sword in hand, the only tool that makes it drop string, and a vine with shears, the only one
        // that makes it drop itself; everything else by an empty hand.
        final Optional<ai.epic.core.api.inventory.ItemKey> tool = this.plant == Plant.COBWEB ? this.sword(picker.actorId())
            : this.plant == Plant.VINE ? this.shears(picker.actorId()) : Optional.empty();
        if (tool.isPresent() && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, picker.actorId(), tool).succeeded()) {
            this.skipUntil.put(spot(cell), currentTick + SKIP_TICKS);
            return;
        }
        if (currentTick < this.pressurePausedUntil) return;
        this.release.accept(picker.actorId());
        if (this.navigating.test(picker.actorId())) return;
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), picker.actorId(), this.plant.action,
            VillagerWorldPositions.blockCenter(picker.world(), cell.x(), cell.y(), cell.z()), tool, cell.block(),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,
                this.plant == Plant.HAY ? picker.snapshot().ownerKey() : picker.resident().owner().ownerKey(),
                Set.of(this.plant.action), this.plant.purpose, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(this.plant.action, cell.block()), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), this.plant==Plant.HAY
        ));
        final String what = picker.resident().identityName() + " " + this.plant.verb + " at " + cell.x() + "," + cell.y() + "," + cell.z();
        final Claim claim = this.claims.remove(key);
        if (submitted.value().isEmpty()) {
            if (claim == null && NAVIGATION_ACTIVE.equals(submitted.code())) {
                this.claims.put(key, new Claim(picker.actorId(), cell, currentTick + CLAIM_TICKS));
                return;
            }
            if (VillagerMutations.playerPlaced(submitted.code())) {
                this.playerPlant(key, picker.world().getUID(), cell);
            }
            // A refusal for Core's pause for server pressure says nothing about the plant: asked again shortly, and no other
            // plant is asked meanwhile.
            this.skipUntil.put(spot(cell), currentTick
                + (VillagerMutations.paused(submitted.code()) ? VillagerMutations.PROVENANCE_RETRY_TICKS : SKIP_TICKS));
            if (VillagerMutations.paused(submitted.code())) {
                this.pressurePausedUntil = currentTick + PRESSURE_PAUSE_TICKS;
            }
            this.logger.info(what + " refused: " + submitted.code() + ".");
            return;
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.picks.put(key, new Pick(picker.actorId(), picker.world().getUID(), cell, request, currentTick, false));
        this.logger.info(what + ".");
    }

    private void end(final String key, final Pick pick, final long currentTick, final boolean alarm) {
        var outcome = this.outcomes.outcome(pick.request());
        if (outcome.isEmpty()) {
            if (!alarm && currentTick < pick.startedTick() + STEP_TIMEOUT_TICKS) return;
            final var id = new WorldActionRequestId(pick.request());
            final var cancellation = this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, id);
            outcome = this.outcomes.outcome(pick.request()).or(() -> cancellation.value()
                .filter(status -> status.requestId().equals(id) && status.actorId().equals(pick.picker()))
                .flatMap(status -> switch (status.state()) {
                    case COMPLETED -> Optional.of(new VillagerWorkOutcomes.Outcome(true, status.detailCode()));
                    case FAILED, REVIEW_REQUIRED -> Optional.of(new VillagerWorkOutcomes.Outcome(false, status.detailCode()));
                    default -> Optional.empty();
                }));
            if (outcome.isEmpty()) {
                if (cancellation.outcome() != ai.epic.core.api.ApiOutcome.NOT_FOUND
                    || !"request_not_found".equals(cancellation.code())) return;
                outcome = Optional.of(new VillagerWorkOutcomes.Outcome(false, "timed_out"));
            }
        }
        this.outcomes.forget(pick.request());
        this.picks.remove(key);
        if (this.plant == Plant.HAY && outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            final var cell=pick.bush();
            VillagerBreakYield.read(this.worldActions,new WorldActionRequestId(pick.request()),pick.picker(),
                pick.world(),cell.x(),cell.y(),cell.z()).stream()
                .filter(yield -> yield.stack().item().value().equals("minecraft:hay_block") && yield.stack().amount()==1)
                .findFirst().ifPresent(yield -> {
                    if (alarm || pick.preempted()) {
                        this.deferredHay.put(key, new DeferredHay(pick.picker(), yield, currentTick + STEP_TIMEOUT_TICKS));
                    } else {
                        this.startHayPickup(key, pick.picker(), yield, false);
                    }
                });
        }
        // A preempted gathering was cut short by another owner, not by its plant, which is not skipped.
        if (!alarm && !pick.preempted() && !outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            if (VillagerMutations.playerPlaced(code)) {
                // the maintainer's rule: a player's block is not an actor's to break; the plant is the player's.
                this.playerPlant(key, pick.world(), pick.bush());
                this.skipUntil.put(spot(pick.bush()), currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
                this.logger.warning("The plant at " + spot(pick.bush()) + " is left alone: a player placed it.");
            } else if (!VillagerMutations.notYet(code)) {
                this.skipUntil.put(spot(pick.bush()), currentTick + SKIP_TICKS);
            }
        }
    }

    private void startHayPickup(final String village, final ActorId actor, final VillagerBreakYield yield, final boolean retry) {
        yield.pickup(this.inventory, actor, 16, "Hay", this.logger).value().ifPresent(request ->
            this.hayPickups.put(village, new HayPickup(actor, yield, request.value(), 0L, retry)));
    }

    /**
     * Cancels a gathering its village's alarm overtook, so the shelter takes the gatherer at once
     * (live 2026-10-28: a farmer still walking to grass when the raid came was shot in the open).
     * The plant is not skipped; a step Core already committed stays committed.
     */
    private void cancel(final String key, final Pick pick) {
        this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(pick.request()));
        this.outcomes.forget(pick.request());
        this.picks.remove(key);
        this.logger.info("Gathering at " + spot(pick.bush()) + " called off: the village is alarmed.");
    }

    /**
     * Whether a resident gathers this plant: wants food for berries; for grass, whoever farms its village, the
     * stand-in farmer of a village with no crop farmer included, with less seed than a farmer needs.
     */
    private boolean wants(final VillagerResidentView view, final VillagerResidentCapture capture) {
        return switch (this.plant) {
            case BERRIES -> this.held(view.actorId(), VillagerNeedsPolicy.FOODS) < VillagerNeedsPolicy.FOOD_WANTED;
            case SEED_GRASS -> VillagerFarmWorkCoordinator.farms(view, capture)
                && this.held(view.actorId(), VillagerNeedsPolicy.SEEDS) < this.seedWanted(view);
            case DEAD_BUSH, HAY, FLOWER -> this.gatherer.test(view);
            case COBWEB -> this.gatherer.test(view) && this.sword(view.actorId()).isPresent();
            case VINE -> this.gatherer.test(view) && this.shears(view.actorId()).isPresent();
        };
    }

    /**
     * A stand-in farmer's need for seed, which its own role does not wish for, so that {@link VillagerGleaning}
     * picks up what the grass it breaks drops and the storehouse and its neighbours bring it seed. A crop farmer
     * wishes for seed by its role ({@link VillagerNeedsPolicy}).
     *
     * @param actorId a resident
     * @return the need while it is its village's stand-in farmer and short of seed, as last seen by {@link #tick}
     */
    public List<ai.epic.villagers.api.VillagerWish> wishes(final ActorId actorId) {
        final int wanted = this.plant != Plant.SEED_GRASS ? 0 : this.farmerSeed.getOrDefault(actorId, 0);
        // A crop farmer wishes for the first seeds by its role; beyond those, and for a stand-in, the wish is reported here.
        if (wanted == 0 || !this.standIns.contains(actorId) && wanted <= VillagerNeedsPolicy.SEEDS_NEEDED) {
            return List.of();
        }
        final int held = this.held(actorId, VillagerNeedsPolicy.SEEDS);
        return held >= wanted ? List.of() : List.of(new ai.epic.villagers.api.VillagerWish(
            ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.BUILDING, VillagerNeedsPolicy.SEEDS,
            wanted, held, "a farmer needs seed for its village's unplanted field"));
    }

    /**
     * Names who gathers {@link Plant#DEAD_BUSH}: a village's fisher with no rod while its village holds too few sticks.
     *
     * @param gatherer whether a resident gathers sticks now
     */
    public void gatherFor(final java.util.function.Predicate<VillagerResidentView> gatherer) {
        this.gatherer = java.util.Objects.requireNonNull(gatherer, "gatherer");
    }

    /**
     * Sets how much seed a village's farmer gathers: beyond the few a farmer's role asks for, as many as its village's
     * field has cells waiting for seed, since a cell with no crop on it and no water near does not stay farmland.
     *
     * @param unplanted a farmer's village's field cells that carry no crop
     */
    public void seedFor(final java.util.function.ToIntFunction<VillagerResidentView> unplanted) {
        this.unplanted = java.util.Objects.requireNonNull(unplanted, "unplanted");
    }

    /** How much seed a farmer should carry: what its role asks, or its village's unplanted cells up to {@link #SEED_MOST}. */
    private int seedWanted(final VillagerResidentView view) {
        return Math.max(VillagerNeedsPolicy.SEEDS_NEEDED, Math.min(SEED_MOST, this.unplanted.applyAsInt(view)));
    }

    /** Reads current available food or seeds for a gathering decision or the farmer's published seed wish. */
    private int held(final ActorId actorId, final List<ai.epic.core.api.inventory.ItemKey> items) {
        return this.inventory.aggregateCounts(actorId).value()
            .map(counts -> items.stream().mapToInt(item -> counts.getOrDefault(item, 0)).sum())
            .orElse(0);
    }

    private boolean canUse(final ActorId actorId) {
        return this.capabilities.availability(actorId, this.plant.capability).value()
            .map(CapabilityAvailability::available).orElse(false);
    }

    private static String spot(final Spot cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    /**
     * One village's gathering under way.
     *
     * @param preempted whether another owner has the gatherer and the action only finishes in Core
     */
    private record Pick(ActorId picker, UUID world, Spot bush, UUID request, long startedTick, boolean preempted) {
        private Pick preempt() {
            return new Pick(this.picker, this.world, this.bush, this.request, this.startedTick, true);
        }
    }

    /** A released gatherer Core refused once while what drove it stopped, its plant, and when the claim ends. */
    private record Claim(ActorId picker, Spot plant, long until) {
    }
}
