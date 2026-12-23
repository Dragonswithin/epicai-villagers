package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.core.VillagerCoreEventRouter;
import ai.epic.villagers.defence.VillagerVillageDefence;
import ai.epic.villagers.population.VillagerPopulationCoordinator;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.role.VillagerGuardKit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Paper lifecycle adapter that composes the Villagers runtime and paces every pass on the
 * server thread. {@link VillagerTickEndSchedule} runs the duty pass and every interstitial
 * callback at the end of a server tick, after that tick's movement packets have been sent, so
 * this work never delays a walking resident's update for the tick it runs on. Passive home-light and forest surveys use interstitial server ticks. Physical placement
 * and its work arbitration remain in the ordinary guard pass. Pit surface surveys also prepare
 * bounded pages of saved terrain before an existing siting deadline. Construction can also rank
 * changed ground repair rows between ticks ahead of its regular material and terrain check.
 * {@link VillagerWorkRounds} assigns the normal forty-tick crafting, storehouse,
 * neighbour handover and smelting checks to successive host passes. Each owner
 * still polls its current operations on every active pass. A finished farm-plot step is adopted before gifts so
 * the farmer can receive a waiting pen bill before the next plot step or walk to a known village stand.
 * A fully supplied pen takes a free farm turn once current work ends and food is stable. A lead
 * shortage backed by an eligible animal feeds the same surface and cave string gathering as a rod order.
 *
 * <p>{@link #start} opens one {@link VillagerCoreEventRouter} subscription: {@code NAVIGATION} ends
 * feed {@link VillagerNavigationOutcomes}; {@code WORLD_ACTION}, {@code INVENTORY}, {@code EXCHANGE}
 * and {@code CONTROL} entity-interaction ends feed {@link VillagerWorkOutcomes}; {@code STATE} reflex
 * episodes feed {@link VillagerReflexEpisodes}; {@code CONTROL} bed entries and wakes feed
 * {@link VillagerBedEntries}; {@code INTERACTION} player uses feed {@link VillagerPlayerGreetings};
 * and {@code ACTOR_LIFECYCLE} deaths feed the replacement coordinator, so no coordinator polls a
 * request or listens to Paper. Every {@link #PERIOD_TICKS} the host runs, in order: reconciliation
 * (every {@link #RECONCILIATION_PERIOD_TICKS}, producing the resident capture the rest read), the
 * admission of due village feature surveys ({@link VillagerFeatureSurveys} refreshes fields,
 * woods, herds and deferred feature standpoints on intervening server ticks), spoken lines ({@link VillagerSpeech}) and labels, guards' defended areas
 * ({@link VillagerGuardAreas}), home claims ({@link VillagerHomeClaims}), gather buildings
 * ({@link VillagerGatherBuildings}, from Core's building survey), wishlists
 * ({@link VillagerWishlists}), publication of complete saved-woods reads ({@link VillagerSavedTrees},
 * with native ground pages observed between host passes), village plans ({@link VillagerConstruction}: recorded plan, wall plan
 * and light posts), greetings, waits at a go-to's goal ({@link VillagerGoalWaits}), travelling traders
 * ({@link VillagerTravellingTraders}), trades between residents
 * ({@link VillagerNeighbourTrades}), encounters between residents ({@link VillagerResidentEncounters},
 * which hold two idle residents facing each other and report to {@link #onEncounterEvents}), the threat watch ({@link VillagerThreatWatch}), villagers' calls for
 * the guards ({@link VillagerDangerCalls}), guard response, the village alert
 * ({@link VillagerVillageAlert}: sieges and, through {@link VillagerRaidWatch}, whole vanilla raids,
 * with off-duty guards called up when too few are on duty), rally points ({@link VillagerRallyPoints})
 * and posted guards ({@link VillagerGuardPosts}) while a village is alarmed, the gather building's
 * ladder column ({@link VillagerLadderPrep}), clear doorways ({@link VillagerDoorwayClearing}) and lost doorsteps
 * ({@link VillagerDoorsteps}),
 * then the economy: plant gathering ({@link VillagerPlantGathering}), picking up needed items
 * ({@link VillagerGleaning}), the village chests ({@link VillagerStorehouse}), hand-overs
 * ({@link VillagerGifts}), crafting ({@link VillagerCrafting}) and smelting
 * ({@link VillagerSmelting}), repairs, walls and light posts ({@link VillagerConstruction}), farm
 * plots ({@link VillagerFarmBuilding}), and cave-web census pages between passes ({@link VillagerCaveSurveySchedule}), the quarry ({@link VillagerQuarry}, told which villages need iron for its iron branch, {@link VillagerIronWant}), the miner's mountain trips for iron before it ({@link VillagerMountainIron}: away from the daily rhythm, home to store through the quarry), the dirt pit
 * ({@link VillagerDirtPit}, whose worker counts with the quarry's) and the storage caps
 * ({@link VillagerStorehouseStock}); then guards' gear ({@link VillagerGuardGear}), meal breaks
 * ({@link VillagerMealBreaks}), guard patrols, shelter from rain and alarms, farm, forest and herd
 * work, feature itineraries, the daily rhythm, engagement facing, and (every
 * {@link #REPLACEMENT_PERIOD_TICKS}) the residents an unpark could not bring back yet ({@link VillagerResidentParking})
 * or Core lost ({@link ai.epic.villagers.population.VillagerLostResidents}), then death replacement and population fill.</p>
 *
 * <p>Every coordinator, and the activity reporter, reads the capture through the alert's overlay,
 * in which called-up guards are active and on duty and the sleepers of an alarmed village with a
 * gather building are awake; the overlay is taken again after the alert's update, so guard posts
 * and every later step see the guards it called up in the same pass (live 2026-10-22, raid 10: a
 * posted guard whose shift ended mid-alarm lost its post for one pass). A guard whose bed still
 * holds it gets no route or dispatch until the rhythm has stood it up. Guard admissions alternate
 * with work or visit admissions so at most one new route request is submitted per pass, and each
 * coordinator is told which actors the others already drive, because Core allows one navigation
 * request per actor. Residents under a conversation hold ({@link VillagerEngagementRegistry}) or a
 * consumer's resident request ({@link VillagerResidentRequests}, run first each pass by
 * {@link VillagerRequestRunner}) count as driven by it: their itineraries, patrols and work
 * sessions are preempted until it ends, and the request owns a held resident's facing; their Core
 * pickups, chest transfers, crafts and interactions are cancelled too ({@link VillagerHoldPreemption},
 * Core API 2.104). The driven set (another owner's walk, a hand-over, a chest trip, a pickup, a meal,
 * a craft, or a field-work request still carrying the worker) is refused {@code resident_busy} by
 * new resident requests, and Villagers' own greeting skips those residents. Residents with an open reflex episode
 * get no new route either, and their visit clock stops; guards on a meal break get none until the
 * meal ends.</p>
 *
 * <p>The host exposes the {@link VillagerPublicViews} the public services read (activity,
 * wishlists, resident requests, {@link VillagerVillageSnapshots}, hold preemption and encounters), reads characters' stored
 * dispositions for hand-overs, greetings and requests (Villagers API 2.5), and
 * binds {@link VillagerCaptureLookout} to village defence so offences are seen by residents and
 * warned of in their own words. Behaviors log residents' activity to one
 * {@link VillagerActivityLogger}, off unless an operator turns it on; {@link VillagerRuntimeLog}
 * writes the lifecycle lines. While {@link VillagerResidentParking} has residents out of Core or is
 * putting them back, a pass runs reconciliation and the parking pass only, and while
 * {@link VillagerEmptyServerRest} has the villages resting because no player is online, it runs
 * reconciliation with every resident's hunger paused
 * ({@link VillagerResidentReconciler#pauseHunger}): no behavior, survey or population fill. Existing death debts can still use their ordinary dawn admission.
 * The rest's first pass ends the guards' patrols and every other walk under way ({@link VillagerRestWalkEnd}; the maintainer,
 * 2026-11-28: "End all walks at rest"), and the call home still sees swimmers through
 * ({@link VillagerCallHome#seeSwimmersThrough}). At the first pass the villages
 * carry on, after a rest or a start, {@link VillagerWakeStagger} gives each resident a turn a few ticks apart, food
 * work first, and every owner of errands, work and routine walks sees it as busy until then. Failures in one
 * pass are logged and the next pass retries.</p>
 *
 * <p>{@link VillagerDutyMaintenance} runs ordinary construction-plan observations and scheduled
 * leftover-door discovery between passes. Safety, active jobs and physical mutation arbitration
 * keep their existing order in the host.</p>
 *
 * <p>The operator's levers and reports over these owners are {@link VillagerOperatorLevers} ({@link #levers}),
 * which reads this host's captures, busy sets and pass counts at each call. {@link VillagerRuntimeReads}
 * ({@link #reads}) gives the AI tools the same owners' answers, to look at only.</p>
 *
 * <p>Size: this file is past the 800-line review point, and the decision is to retain the pass order and the
 * work-arbitration builders here ({@code tick}, {@code preemptWork}, {@code holdPreemption}, {@code tradeWork},
 * {@code repairWork}, the busy-set helpers). The pass order is one cohesive sequence, each owner seeing the ones before
 * it as busy, and there is no host-level test to show a move of it behaviour-free; a pass-order harness comes first
 * (Minds, as director, 2026-11-15). Owners' reads that stood here have moved to their owners (VillagerKeepClear,
 * VillagerChestReads, VillagerReliefFacts, VillagerHostileDeaths, VillagerErrandHolds, VillagerCallHome,
 * VillagerGatherBuildings), and composition shrinks by giving coordinators their own composers.</p>
 */
public final class VillagerRuntimeHost {
    /**
     * Ticks from enable to the first pass: one second, so a village is directed as near the start as Core's rebinding
     * allows (Minds, as director, 2026-11-15: with eight seconds, Lina died before the first pass after a restart).
     */
    static final long STARTUP_DELAY_TICKS = 20L;
    static final long PERIOD_TICKS = 10L;
    static final long RECONCILIATION_PERIOD_TICKS = 40L;
    static final long REPLACEMENT_PERIOD_TICKS = 100L;
    /** Cobblestone a village's chests hold before its crafters swap wooden tools for stone ones: a pickaxe's head. */
    private static final int STONE_TOOL_COBBLESTONE = 3;
    /** Blocks from a player within which residents' encounter talk counts as heard. */
    private static final double HEARING_BLOCKS = 24.0D;

    private final JavaPlugin plugin;
    private final VillagerCoreEventRouter events;
    private final VillagerNavigationOutcomes outcomes = new VillagerNavigationOutcomes();
    private final VillagerWorkOutcomes workOutcomes = new VillagerWorkOutcomes();
    private final VillagerReflexEpisodes episodes;
    private final VillagerPlayerGreetings greetings;
    private final VillagerPlayerRecognition recognition;
    private Runnable residentEventMaintenance=()->{};
    private final VillagerGoalWaits goalWaits;
    private final VillagerTravellingTraders traders;
    private final VillagerDoorBarricade doorBarricade;
    private final EpicAiCoreApi api;
    private final VillagerNeighbourTrades neighbourTrades;
    private final VillagerResidentEncounters encounters;
    private final VillagerResidentReconciler reconciler;
    private final VillagerRelocations relocations;
    private Runnable forgottenSweep = () -> { };
    private Runnable lostBeds = () -> { };
    private final ai.epic.villagers.population.VillagerLostResidents lostResidents;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerFeatureSurveys featureSurveys;
    private final VillagerGuardPatrolCoordinator guards;
    private final VillagerFeatureRoamCoordinator roam;
    private final VillagerDailyRhythmCoordinator rhythm;
    private final VillagerThreatWatch watch;
    private final VillagerGuardResponseCoordinator guardResponse;
    private final VillagerMealBreaks upkeep;
    private final VillagerGuardGear gear;
    private final VillagerVillageAlert alert = new VillagerVillageAlert();
    /** The database meta name holding the villages alarmed at the last stop, comma-separated. */
    static final String ALARMED_AT_STOP = "alarmed_at_stop";
    private ai.epic.villagers.storage.VillagerDatabase stateDatabase;

    /** A night guard needs current evidence of a usable sword and armour for watch and call-up. */
    static boolean nightReady(final InventoryService inventory, final ActorId actorId) {
        return inventory.aggregateCounts(actorId).value().map(VillagerGuardKit::nightReady).orElse(false);
    }

    private static final int LEAD_STRING_REQUIRED = ai.epic.villagers.role.VillagerRecipeBook
        .recipe(new ai.epic.core.api.inventory.ItemKey("minecraft:lead")).orElseThrow().ingredients().stream()
        .filter(ingredient -> ingredient.accepted().contains(VillagerWebString.STRING))
        .mapToInt(ai.epic.villagers.role.VillagerRecipeBook.Ingredient::count).sum();

    /** Reads whether Core still owns native navigation for the actor on the server thread. */
    static boolean nativeNavigationActive(final EpicAiCoreApi api, final ActorId actor) {
        return api.actors().activity(actor).value().map(activity -> activity.navigation().isPresent()).orElse(false);
    }

    /** Applies the two workshop demands to physically counted communal string. */
    static boolean needsGatheredString(boolean rodDemand, boolean leadDemand, int stored) {
        return rodDemand && stored < 2 || leadDemand && stored < LEAD_STRING_REQUIRED;
    }

    /** An unreadable body supplies no evidence for placing the guard in weaponless shelter. */
    static boolean armed(final InventoryService inventory, final ActorId actorId) {
        return inventory.aggregateCounts(actorId).value().map(VillagerGuardKit::armed).orElse(true);
    }

    /** Keeps the villages alarmed now, for {@link VillagerVillageAlert#carryOver} at the next start. */
    private void keepAlarms() {
        if (this.stateDatabase == null) {
            return;
        }
        try {
            this.stateDatabase.meta(ALARMED_AT_STOP, String.join(",", this.alert.alarmedVillages()));
        } catch (java.io.IOException failure) {
            this.activity.warning("The villages alarmed at the stop could not be kept (" + failure.getMessage() + ").");
        }
    }
    private final VillagerRaidWatch raids;
    private final VillagerDangerCalls calls;
    private final VillagerShelterCoordinator shelter;
    private final VillagerFarmWorkCoordinator farms;
    private final VillagerCropDropTrace cropDropTrace;
    private final VillagerForestWorkCoordinator forests;
    /** Has each village's fisherman, or one stand-in, fish. */
    private final VillagerFishing fishing;
    /** Grows the villages' crops and planted saplings while no player is near. */
    private final VillagerUnattendedGrowth growth;
    private final VillagerNaturalSpawning naturalSpawning;
    private final VillagerBoatTravel boatTravel;
    private final VillagerCarriedBoatDispatch carriedNavigation;
    /** Fresh Core21 full-bill configuration evidence; uncovered variants remain UNKNOWN. */
    private final VillagerTreeReplantPolicy.GrowthClearance treeGrowthClearance;
    private final VillagerHerdWorkCoordinator herds;
    private final VillagerMountTaming mounts;
    private final VillagerHorseSaddling saddling;
    private final boolean livestockWork;
    private final VillagerEngagementFacing facing;
    private final VillagerLabelSync labels;
    private final VillagerSpeech speech;
    private final VillagerGuardAreas guardAreas;
    private final VillagerHomeClaims homes;
    private final VillagerGatherBuildings gatherBuildings;
    private final VillagerRallyPoints rally;
    private final VillagerLadderPrep ladderPrep;
    private final VillagerDoorwayClearing doorways;
    private final VillagerWishlists wishlists;
    private final VillagerGleaning gleaning;
    private final VillagerPlantGathering berries;
    private final VillagerPlantGathering seeds;
    /** Dead bushes broken for sticks by a fisher whose rod waits on them. */
    private final VillagerPlantGathering deadBushes;
    /** Cobwebs cut with a sword for string when a fisher's rod waits on it. */
    private final VillagerPlantGathering cobwebs;
    /** Wild flowers picked for a crafter's dye, and vines cut with shears ("Vanilla way"). */
    private final VillagerPlantGathering flowers;
    private final VillagerPlantGathering vines;
    private final VillagerPlantGathering hay;
    /** Trips into nearby caves for cobwebs' string, with their way back. */
    private final VillagerCaveCobwebs caveCobwebs;
    private final VillagerCaveWebScan caveScan = new VillagerCaveWebScan(VillagerQuarrySites.paper(),
        world -> Bukkit.getWorld(world.getUID()) == world);
    private final VillagerCaveSurveySchedule caveCensus = new VillagerCaveSurveySchedule(caveScan);
    private final VillagerFarmBuilding farmBuilding;
    private final java.util.function.Supplier<Set<ActorId>> hungryFarmers;
    private final VillagerSavedTrees savedTrees;
    private final VillagerFarPlantSurvey farPlants = new VillagerFarPlantSurvey(VillagerPlantGathering::readColumns,
        world -> Bukkit.getWorld(world.getUID()) == world);
    private final VillagerConstruction construction;
    private VillagerDutyMaintenance maintenance;
    private final java.util.function.Predicate<VillagerResidentCapture> currentMaintenanceRoster;
    private final VillagerStorehouse storehouse;
    private final VillagerGifts gifts;
    private final VillagerCrafting crafting;
    private final VillagerGuestBedCrafting guestBedCrafting;
    private final VillagerGuestBeds guestBeds;
    private final VillagerPersonalStorageClaims personalStorageClaims;
    private final VillagerPersonalStorage personalStorage;
    private final VillagerSmelting smelting;
    private final VillagerStorehouseStock stock;
    private final VillagerQuarry quarry;
    /** A miner's trips to a mountain tunnel for iron, before the quarry's y 16 branch. */
    private final VillagerMountainIron mountain;
    private final VillagerDirtPit dirtPit;
    /** The dirt pit's siting reads, reaching chunks nobody loaded through Core (Core API 3.3). */
    private final VillagerSavedGround pitGround;
    /** Mends houses a blast or a taker opened without a witnessed claim. */
    private final VillagerHouseGaps houseGaps;
    /** Covers open lava inside villages ("Cover village lava"). */
    private final VillagerLavaCover lavaCover;
    /** Logs stripped with an axe for repairs ("Vanilla way"). */
    private final VillagerLogStripping logStripping;
    /** A village's counts for relief by trader, and whether it is in famine. */
    private final VillagerReliefFacts reliefFacts;
    /** What a village's pits and gardens keep clear of. */
    private final VillagerKeepClear keepClear;
    /** Residents' kills of hostile mobs, from Core's events, told as village events (API 3.10). */
    private final VillagerResidentKills kills;
    /** The ledger of what residents owe players and their villages' stores, left out of every inventory read here. */
    private final VillagerObligations obligations;
    private final VillagerCraftDispatch craftDispatch;
    private final VillagerLoadReconciliation loadReconciliation;
    /** Core's API with what residents owe left out of their pockets, and the one unfiltered read of a body. */
    private final VillagerObligationReads obligationReads;
    /** Keeps Core's food reserve on each body equal to the food it owes players, so the eating reflex leaves it (API 3.8). */
    private VillagerFoodReserves foodReserves;
    /** Names the owner of a resident found outside its village's height band. */
    private final VillagerOffLevelWatch offLevel;
    /** Whether {@link #stop} runs: the server stops, or the plugin is disabled, and no pass comes after. */
    private boolean serverStopping;
    /** Villages waiting on dirt for their plots, where getting dirt is food work. */
    private final VillagerDirtFoodWork dirtFoodWork;
    /** Residents' outings to friends and pastimes in their free time (Villagers API 3.3). */
    private final VillagerLeisure leisure;
    private final VillagerPitExit pitExit;
    private final VillagerLeafEscape leafEscape;
    /** Whoever stands, waiting or idle, in a block that hurts it steps out to the nearest harmless place. */
    private final VillagerHarmfulGround harmfulGround;
    /** Walks a resident down from a roof or ledge it cannot leave within its safe drop. */
    private final VillagerPerchExit perchExit;
    /**
     * Residents trapped where they stand: no errand, work or routine walk while they wait to try again, and, when
     * trapped crawling, no hole, leaf or perch exit either.
     */
    private final VillagerTrappedBodies trapped;
    /** Ticks between looks for bodies lying in a bed though awake by their day. */
    private static final long LYING_CHECK_TICKS = 40L;
    private long nextLyingCheckTick = Long.MIN_VALUE;
    /** Awake residents found lying in a bed at the last look, whom no owner is to walk until they stand. */
    private final Set<ActorId> lyingAwake = new HashSet<>();
    private final VillagerHillErrands hillErrands;
    /** Has a hill farmer store its harvest when its stay at home begins. */
    private final VillagerHillHarvestStore hillHarvest;
    private final VillagerBedsideWalks bedside;
    private final VillagerGardens gardens;
    /** Has a village in famine kill an animal beyond the herd it keeps. */
    private final VillagerFamineHunt famineHunt;
    private final VillagerStringHunt stringHunt;
    private final java.util.function.Predicate<VillagerResidentView> gatherString;
    /** Names who harvests and bakes for a village whose farmers are all at the edge of starving. */
    private final VillagerEdgeStandIns edgeStandIns;
    /** Has a stand-in farmer wish for a hoe while its village has ground to till. */
    private final VillagerHoeWishes hoeWishes;
    private final VillagerChestReads chestReads;
    private long nextChestSayTick = Long.MIN_VALUE;
    private final VillagerGardenTilling gardenTilling;
    private final java.util.function.Predicate<VillagerResidentCapture.Village> bucketMeans;
    private final VillagerGuardPosts guardPosts;
    private final VillagerHomeLights homeLights;
    private final VillagerReplacementCoordinator replacements;
    private final VillagerDeathPlaces deathPlaces;
    private final VillagerErrandHolds errandHolds;
    private final VillagerCallHome callHome;
    private final VillagerFieldDays fieldDays;
    private final VillagerPopulationCoordinator population;
    private final VillagerEngagementRegistry engagements;
    /** Ends a consumer's talk, with notice, for Villagers' own reasons: an alarm, the night, a starving neighbour. */
    private final VillagerTalkEndings talkEndings;
    /** The residents the hand-overs held busy last pass, which the talk endings read a free giver by. */
    private Set<ActorId> lastGiftsBusy = Set.of();
    private final VillagerResidentRequests requests;
    private final VillagerStoreStock storeStock;
    private final VillagerPublicViews views;
    private final VillagerHoldPreemption holds;
    private Set<ActorId> driven = Set.of();
    /** {@link #driven} leaving out residents held only because they starve with no food carried: a hand-back may still use them. */
    private Set<ActorId> drivenButStarving = Set.of();
    /** The operator's levers and reports over these owners. */
    private final VillagerOperatorLevers levers;
    /** What the AI tools may read of these owners. */
    private final VillagerRuntimeReads reads;
    /** Last pass's economy owners and the residents each drives, in the order they ran, to name what keeps a resident. */
    private Map<String, Set<ActorId>> lastHolders = Map.of();
    /** The server ticks at which a pass last began, last ran through to its end, and last rested or found the villages parked. */
    private long lastPassBegan = Long.MIN_VALUE;
    private long lastPassEnded = Long.MIN_VALUE;
    private long lastPassIdle = Long.MIN_VALUE;
    /** The first pass of the villages' present rest or park, in which no behaviour ran; MIN_VALUE while they work. */
    private long idleSince = Long.MIN_VALUE;
    private long lastCraftIdleCredit;
    /** Until when the storehouse serves no want, the crafters' look after the last turn of a wake not yet having run. */
    private long ordersAfterWake = Long.MIN_VALUE;
    private long passesFailed;
    private final VillagerActivityReporter activityReporter;
    private final VillagerPolicyActivities policyActivities;
    private final VillagerRuntimeLog log;
    private final VillagerResidentParking parking;
    private final VillagerActivityLogger activity;
    /** Residents cut off from where their walks go, shared by the walk home, shelter and the field watch. */
    private final VillagerCutOff cutOff;
    private final VillagerEmptyServerRest rest;
    /** Spreads the residents' first walks after the villages wake. */
    private final VillagerWakeStagger wake;
    private VillagerResidentCapture capture = VillagerResidentCapture.incomplete(0L);
    private VillagerResidentCapture dutyCapture = this.capture;
    /** Paces the duty pass and every interstitial callback after each tick's movement packets. */
    private final VillagerTickEndSchedule afterTick;
    private final VillagerTickEndSchedule.TickEnd tickEnd;
    private Runnable task;
    private long nextReconciliationTick;
    private long nextReplacementTick;
    private boolean guardSubmissionTurn = true;

    /**
     * Composes the production host.
     *
     * @param plugin owning plugin
     * @param coreApi Core's API as it is; the owners read it with what residents owe left out ({@link VillagerObligationReads})
     * @param roster durable resident roster
     * @param directory live binding index shared with the public services
     * @param replacements death-replacement coordinator
     * @param population population-fill coordinator
     * @param engagements conversation holds shared with the public engagement service
     * @param presentation character presentation, skin choice, and label mode
     * @param labelPreferences players who hid residents' labels
     * @param settings the operator's greeting and livestock choices
     * @param parking whether residents are in Core; behaviors and fills run only while active
     * @param defence the village hostility adapter: it finds residents, witnesses, and speakers
     *     through the latest capture, and guards are sent at the players it holds hostile
     * @param activity where every behavior logs its residents' activity
     * @param requestRegistry consumers' resident requests, shared with the public request service
     * @param requestSettings the operator's enabled request kinds
     * @param dispositions characters' stored dispositions, read by hand-overs, greetings and requests
     * @param values what things are worth, read from Core's economy, which prices residents' trades
     * @param warnings optional literal warning presentation
     * @param villageNames the name a consumer stored for a village, if any (Villagers API 2.14)
     */
    public VillagerRuntimeHost(
        final JavaPlugin plugin,
        final EpicAiCoreApi coreApi,
        final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory,
        final VillagerReplacementCoordinator replacements,
        final VillagerPopulationCoordinator population,
        final VillagerEngagementRegistry engagements,
        final VillagerResidentPresentation presentation,
        final VillagerLabelPreferences labelPreferences,
        final VillagerBehaviorSettings settings,
        final ai.epic.villagers.economy.VillagerEconomySettings economy,
        final VillagerResidentParking parking,
        final VillagerVillageDefence defence,
        final ai.epic.villagers.storage.VillagerDatabase database,
        final VillagerActivityLogger activity,
        final VillagerRequestRegistry requestRegistry,
        final VillagerRequestSettings requestSettings,
        final ai.epic.villagers.population.VillagerDispositionStore dispositions,
        final ai.epic.villagers.economy.VillagerTradeValues values,
        final java.util.function.Function<String, java.util.Optional<String>> villageNames,
        final VillagerWarningPresentations warnings
    ) {
        java.util.Objects.requireNonNull(villageNames, "villageNames");
        // What residents owe players and their stores (VillagerObligations) is left out of every inventory read the owners below
        // make.
        this.craftDispatch=new VillagerCraftDispatch(new VillagerCraftTasks(database,activity),coreApi.inventory(),activity);
        this.obligations = new VillagerObligations(new VillagerObligationStore(database), System::currentTimeMillis, activity);
        this.craftDispatch.accounting(this.obligations);
        this.obligations.craftPending(this.craftDispatch::unresolved,this.craftDispatch::readable);
        this.obligations.returnWorlds(identity -> directory.residents().stream().filter(resident -> resident.identityId().equals(identity))
            .findFirst().map(resident -> resident.owner().worldUuid()));
        this.loadReconciliation = new VillagerLoadReconciliation(this.obligations,
            identity -> directory.residents().stream().filter(resident -> resident.identityId().equals(identity)).findFirst()
                .flatMap(resident -> coreApi.actors().snapshot(resident.actorId()).value()
                    .filter(actor -> actor.position().map(position -> position.worldId().equals(resident.owner().worldUuid())).orElse(false))
                    .map(actor -> new VillagerLoadReconciliation.Character(resident.actorId(), resident.owner().worldUuid(), resident.createdAtMillis()))),
            exchange -> coreApi.trades().completed(exchange).value(), System::currentTimeMillis);
        this.obligationReads = new VillagerObligationReads(this.obligations);
        this.offLevel = new VillagerOffLevelWatch(activity);
        final EpicAiCoreApi api = this.obligationReads.coreApi(java.util.Objects.requireNonNull(coreApi, "coreApi"),
            actorId -> directory.residentForActor(actorId).map(ai.epic.villagers.population.VillagerResident::identityId));
        this.parking = java.util.Objects.requireNonNull(parking, "parking");
        this.currentMaintenanceRoster = original -> original.residents().stream().allMatch(view ->
            !replacements.replacingCharacter(view.resident().bedSlotKey()) &&
                roster.byBedSlot(view.resident().bedSlotKey()).filter(view.resident()::equals).isPresent());
        this.api = java.util.Objects.requireNonNull(api, "api");
        this.treeGrowthClearance=new VillagerTreeGrowthClearance();
        this.plugin = java.util.Objects.requireNonNull(plugin, "plugin");
        this.afterTick = new VillagerTickEndSchedule(Bukkit::getCurrentTick, failure -> plugin.getLogger().log(
            Level.SEVERE, "A Villagers end-of-tick pass failed.", failure));
        this.tickEnd = new VillagerTickEndSchedule.TickEnd(this.afterTick);
        this.activity = java.util.Objects.requireNonNull(activity, "activity");
        // Its line goes to the plugin's own log: a resident cut off is to be seen whether activity lines are on or not.
        this.cutOff = new VillagerCutOff(VillagerActivityLogger.plain(this.activity));
        this.rest = new VillagerEmptyServerRest(plugin.getLogger());
        this.wake = new VillagerWakeStagger(plugin.getLogger());
        final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();
        final VillagerBedEntries beds = new VillagerBedEntries(
            api.control(), api.capabilities(), api.state(), this.activity
        );
        this.episodes = new VillagerReflexEpisodes(
            actorId -> directory.residentForActor(actorId).isPresent()
        );
        this.goalWaits = new VillagerGoalWaits(engagements,
            id -> java.util.Optional.ofNullable(Bukkit.getPlayer(id)).map(org.bukkit.entity.Player::getLocation));
        requestRegistry.subscribe(this.goalWaits::onRequestEnded);
        this.greetings = new VillagerPlayerGreetings(
            actorId -> directory.residentForActor(actorId).isPresent(), settings.greetingTicks(),
            dispositions.forActors(directory::residentForActor, ai.epic.villagers.api.VillagerDisposition.SOCIABILITY),
            dispositions.forActors(directory::residentForActor, ai.epic.villagers.api.VillagerDisposition.TRUST)
        );
        this.recognition=new VillagerPlayerRecognition(database,directory::residentForActor,
            request->api.trades().completed(request).value(),System::currentTimeMillis,this.activity);
        this.greetings.recognition(this.recognition::read);
        final java.util.function.Predicate<ActorId> nightReady = actorId -> nightReady(api.inventory(), actorId);
        this.alert.callUpOnly(nightReady);
        this.reconciler = new VillagerResidentReconciler(
            api.actors(),
            api.mannequins(),
            presentation,
            beds,
            roster,
            directory,
            Bukkit::getWorld,
            System::currentTimeMillis,
            this.activity,
            owner -> population.provisioning(owner) || replacements.replacing(owner),
            // An inventory Core has not read yet says nothing: a guard is not judged unarmed, and put to bed, on it
            // (live 2026-11-13: day guard Joren was put to bed ten seconds after each of five restarts and woken ten
            // seconds later, when his weapon was read).
            settings.mobTargeting(), nightReady, actorId -> armed(api.inventory(), actorId)
        );
        this.personalStorageClaims = new VillagerPersonalStorageClaims(database, this.activity);
        this.catalog = new VillagerVillageFeatureCatalog(resolver);
        this.catalog.communalStorage(this.personalStorageClaims::communal);
        this.guards = new VillagerGuardPatrolCoordinator(
            api.navigation(), this.outcomes, this.catalog, VillagerGuardPatrolCoordinator::openSky, new VillagerPathWaypoints(), this.activity::info
        );
        this.roam = new VillagerFeatureRoamCoordinator(api.navigation(), this.outcomes, this.catalog);
        this.roam.physicalState(api.state());
        // A stroll keeps to the village's level, as a leisure outing does (Georgia's drowning, 2026-11-15).
        this.roam.levelWay(new VillagerLevelWay(VillagerQuarrySites.paper()));
        this.roam.logger(this.activity);
        this.roam.diligence(identity->dispositions.of(identity).value(ai.epic.villagers.api.VillagerDisposition.DILIGENCE),
            ()->java.util.concurrent.ThreadLocalRandom.current().nextDouble());
        this.rhythm = new VillagerDailyRhythmCoordinator(api.navigation(), this.outcomes, beds, resolver);
        this.rhythm.cutOff(this.cutOff);
        this.rhythm.digOut(new VillagerDigOutGoal(VillagerQuarrySites.paper()));
        this.watch = new VillagerThreatWatch(api.perception(), (player, village) ->
            java.util.Optional.ofNullable(this.capture.villages().get(village))
                .map(found -> defence.hostile(player, village, found.world()))
                .orElse(false)
        );
        this.guardResponse = new VillagerGuardResponseCoordinator(api.control(), api.actors(), this.watch,
            (threat, village) -> java.util.Optional.ofNullable(this.capture.villages().get(village))
                .filter(found -> java.util.Optional.ofNullable(Bukkit.getEntity(threat))
                    .map(entity -> found.defendedArea().contains(entity.getLocation()))
                    .orElse(false))
                .map(found -> Bukkit.getPlayer(threat) == null || defence.hostile(threat, village, found.world()))
                .orElse(false)
        );
        this.upkeep = new VillagerMealBreaks(api.state(), api.inventory(), this.activity);
        this.gear = new VillagerGuardGear(api.inventory(), VillagerGuardGear::dark, this.activity);
        this.guardResponse.courage(identity->dispositions.of(identity).value(ai.epic.villagers.api.VillagerDisposition.COURAGE));
        this.gatherBuildings = new VillagerGatherBuildings(api.survey(), this.activity);
        // A bed in a house open to the outside is no home until it is mended: its owner sleeps as a guest in a closed house
        // ("Hold until closed": "takes its own bed once the house is repaired").
        this.rhythm.nightHomes(view -> this.openHouse(view.villageKey(), view.resident().owner().bedX(), view.resident().owner().bedY(),
                view.resident().owner().bedZ())
            ? VillagerNightHomes.Home.NEEDS_GUEST
            : VillagerNightHomes.read(view.world(), view.resident().owner(), api.control()::bedSnapshot));
        // A resident whose permanent bed is missing or obstructed is a guest at night: indoors in its village's gather building, or by the
        // bed of the nearest neighbour whose bed is a home (Minds, as director, 2026-11-15: Wesley's buried bed).
        this.rhythm.guests(view -> {
            final org.bukkit.World world = view.world();
            final ai.epic.villagers.subject.VillageBedOwnerKey owner = view.resident().owner();
            if (this.rhythm.homeOf(view) != VillagerNightHomes.Home.NEEDS_GUEST) {
                return List.of();
            }
            // Every place it may be a guest, nearest its bed first within each kind: the gather building's stances, then a
            // stand indoors beside each neighbour's bed that is a home; the rhythm passes over one it could not reach.
            final java.util.Comparator<VillagerDailyRhythmCoordinator.GuestPlace> nearBed = java.util.Comparator.comparingDouble(place ->
                Math.hypot(place.at().getX() - owner.bedX(), place.at().getZ() - owner.bedZ()));
            final List<VillagerDailyRhythmCoordinator.GuestPlace> places = new java.util.ArrayList<>(this.gatherBuildings.building(view.villageKey())
                .map(building -> building.stances().stream()
                    .flatMap(stance -> ai.epic.villagers.core.VillagerWorldPositions.toLocation(stance, Bukkit::getWorld).stream())
                    // A building's stances share its one way in: refused, they are passed over together.
                    .map(at -> new VillagerDailyRhythmCoordinator.GuestPlace(at, "the gather building of " + view.villageKey()))
                    .sorted(nearBed).toList())
                .orElse(List.of()));
            this.dutyCapture.residents().stream()
                .filter(other -> other.villageKey().equals(view.villageKey()) && !other.actorId().equals(view.actorId()))
                .filter(other -> this.rhythm.homeOf(other) == VillagerNightHomes.Home.USABLE)
                .map(other -> other.resident().owner())
                // Indoors beside the bed, not the homestead stand, which may be out of doors.
                .flatMap(bed -> VillagerDailyRhythmCoordinator.indoorsBeside(world, bed.bedX(), bed.bedY(), bed.bedZ()).stream()
                    .map(at -> new VillagerDailyRhythmCoordinator.GuestPlace(at, "the bed at " + bed.bedSlotKey())))
                .sorted(nearBed)
                .forEach(places::add);
            return places;
        }, VillagerActivityLogger.plain(this.activity));
        this.raids = new VillagerRaidWatch(VillagerRaidWatch.paper(), this.activity);
        this.rally = new VillagerRallyPoints(api.actors(), this.gatherBuildings, resolver, this.activity);
        this.ladderPrep = new VillagerLadderPrep(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, this.gatherBuildings,
            (world, x, y, z) -> world.getBlockAt(x, y, z).getType().getKey().toString(), java.time.Instant::now,
            this.activity
        );
        this.doorways = new VillagerDoorwayClearing(
            api.worldActions(), api.capabilities(), this.workOutcomes, this.gatherBuildings,
            new VillagerDoorwaySurvey(VillagerDoorwaySurvey.paper()), java.time.Instant::now, this.activity
        );
        this.doorways.doorsteps(new VillagerDoorsteps(api.worldActions(), api.inventory(), this.workOutcomes, this.gatherBuildings,
            new VillagerDoorwaySurvey(VillagerDoorwaySurvey.paper()), VillagerQuarrySites.paper(), java.time.Instant::now, this.activity));
        // An idle resident off its village's level walks back to the cell outside its own home door (
        // "Stroll and leisure"); a walk back that finds no way is the shared cut-off's to count.
        final VillagerDoorwaySurvey homeDoors = new VillagerDoorwaySurvey(VillagerDoorwaySurvey.paper());
        this.roam.homeDoors(view -> homeDoors.homeDoorway(view.world(), view.resident().owner().bedX(), view.resident().owner().bedY(),
                view.resident().owner().bedZ(), this.gatherBuildings.surveyed(view.villageKey()))
            .map(door -> new org.bukkit.Location(view.world(), door.x() + door.stepX() + 0.5D, door.y(), door.z() + door.stepZ() + 0.5D)));
        this.roam.cutOff(this.cutOff);
        // The crafters' materials, the miners' torches and the builders' blocks join their wishlists;
        // those owners read the wishlists, so they come after.
        final java.util.concurrent.atomic.AtomicReference<VillagerCrafting> crafters = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerSmelting> smelters = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerQuarry> miners = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerMountainIron> mountainMiners = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerDirtPit> diggers = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerConstruction> builders = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerFarmBuilding> plots = new java.util.concurrent.atomic.AtomicReference<>();
        // The garden tilling's hoe wish, set once that owner exists.
        final java.util.concurrent.atomic.AtomicReference<java.util.function.Function<ActorId, java.util.List<ai.epic.villagers.api.VillagerWish>>> gardenWishes =
            new java.util.concurrent.atomic.AtomicReference<>(actorId -> java.util.List.of());
        final java.util.concurrent.atomic.AtomicReference<VillagerPersonalStorage> privateStorage = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerGuestBedCrafting> guestCrafters = new java.util.concurrent.atomic.AtomicReference<>();
        this.homeLights = new VillagerHomeLights(api.worldActions(), api.inventory(), this.workOutcomes,
            this.gatherBuildings, VillagerHomeLights.paper(), java.time.Instant::now, this.activity);
        this.lavaCover = new VillagerLavaCover(api.worldActions(), api.inventory(), java.time.Instant::now, this.activity);
        this.logStripping = new VillagerLogStripping(api.worldActions(), api.inventory(),
            village -> builders.get() == null ? Set.of() : builders.get().repairs().shortItems(village), java.time.Instant::now, this.activity);
        final java.util.concurrent.atomic.AtomicReference<VillagerHoeWishes> hoeWishes = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerFishing> fishers = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerHerdWorkCoordinator> herders = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<VillagerHorseSaddling> saddlers = new java.util.concurrent.atomic.AtomicReference<>();
        this.wishlists = new VillagerWishlists(
            api.inventory(), actorId -> directory.residentForActor(actorId).isPresent(),
            // Shovels, lights, herd buckets and fishing rods cannot be a needed hoe, pickaxe or furnace.
            // Keep the order of every provider, including open-ended material bills for construction and crafting.
            (actorId, earlierOnly) -> java.util.stream.Stream.of(crafters.get().wishes(actorId), smelters.get().wishes(actorId),
                miners.get().wishes(actorId), mountainMiners.get() == null ? List.<VillagerWish>of() : mountainMiners.get().wishes(actorId),
                earlierOnly ? List.<VillagerWish>of() : diggers.get().wishes(actorId),
                builders.get().wishes(actorId), plots.get().wishes(actorId),
                this.ladderPrep.wishes(actorId), earlierOnly ? List.<VillagerWish>of() : homeLights.wishes(actorId),
                earlierOnly ? List.<VillagerWish>of() : this.doorways.wishes(actorId),
                earlierOnly ? List.<VillagerWish>of() : this.lavaCover.wishes(actorId),
                earlierOnly ? List.<VillagerWish>of() : this.logStripping.wishes(actorId),
                gardenWishes.get().apply(actorId),
                earlierOnly || privateStorage.get() == null ? List.<VillagerWish>of() : privateStorage.get().wishes(actorId),
                guestCrafters.get() == null ? List.<VillagerWish>of() : guestCrafters.get().wishes(actorId),
                hoeWishes.get() == null ? List.<VillagerWish>of() : hoeWishes.get().wishes(actorId),
                this.seedGrass() == null ? List.<VillagerWish>of() : this.seedGrass().wishes(actorId),
                earlierOnly || herders.get() == null ? List.<VillagerWish>of() : herders.get().wishes(actorId),
                earlierOnly || fishers.get() == null ? List.<VillagerWish>of() : fishers.get().wishes(actorId),
                earlierOnly || saddlers.get() == null ? List.<VillagerWish>of() : saddlers.get().wishes(actorId))
                .flatMap(List::stream).toList()
        );
        // Ends a resident's patrol and roam before another owner walks it.
        final java.util.function.Consumer<ActorId> release = actorId -> {
            this.guards.preempt(actorId, Bukkit.getCurrentTick());
            this.endStroll(actorId, Bukkit.getCurrentTick());
        };
        this.lavaCover.release(release);
        this.lavaCover.suspended(actorId -> api.diagnostics().actorProcessing(actorId).value()
            .map(ai.epic.core.api.diagnostics.ActorProcessing::bodySuspended).orElse(false));
        this.callHome = new VillagerCallHome(api.navigation(), actorId -> {
            release.accept(actorId);
            this.preemptWork(actorId, Bukkit.getCurrentTick());
        }, VillagerCallHome.paper(), view -> view.position() == null || miners.get() == null ? java.util.Optional.empty()
            // Every stair of every quarry the village has dug, the ended and left ones too, since a body may still stand in one.
            : miners.get().quarries(view.villageKey()).stream().flatMap(quarry -> quarry.stairDirections().stream()
                .map(direction -> ai.epic.villagers.mining.VillagerQuarryLayout.wayUp(quarry.x(), quarry.z(), quarry.surfaceY(), direction,
                    quarry.bottomY(), view.position().getBlockX(), view.position().getBlockY(), view.position().getBlockZ(), VillagerCallHome.STAIR_STEPS))
                .flatMap(java.util.Optional::stream)).findFirst()
                .map(cell -> new org.bukkit.Location(view.world(), cell.x() + 0.5D, cell.y(), cell.z() + 0.5D)), this.activity);
        this.callHome.activity(actorId -> api.actors().activity(actorId).value());
        this.berries = new VillagerPlantGathering(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, VillagerPlantGathering.Plant.BERRIES,
            VillagerPlantGathering.paper(),
            villageKey -> plots.get() == null ? java.util.List.of() : plots.get().berryRows(villageKey),
            release, java.time.Instant::now, this.activity
        );
        this.seeds = new VillagerPlantGathering(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, VillagerPlantGathering.Plant.SEED_GRASS,
            VillagerPlantGathering.paper(), villageKey -> java.util.List.of(),
            release, java.time.Instant::now, this.activity
        );
        this.gleaning = new VillagerGleaning(
            api.perception(), api.inventory(), this.workOutcomes, this.wishlists::wishes,
            release, new VillagerLevelWay(VillagerQuarrySites.paper()),
            this.activity
        );
        final java.util.function.Predicate<ActorId> navigating = actorId -> nativeNavigationActive(api, actorId);
        this.berries.navigating(navigating);
        this.gleaning.navigating(navigating);
        plugin.getServer().getPluginManager().registerEvents(this.gleaning,plugin);
        final var killLoot = new VillagerKillLoot(plugin);
        this.gleaning.killLoot(killLoot);
        plugin.getServer().getPluginManager().registerEvents(killLoot, plugin);
        this.storehouse = new VillagerStorehouse(
            api.inventory(), this.workOutcomes, this.catalog, VillagerStorehouse.paper(), this.wishlists::wishes,
            release,
            this.activity
        );
        java.util.function.Function<ActorId,Set<ai.epic.core.api.inventory.ItemKey>> reservedGoods = actor -> {
            var farm = new java.util.HashSet<ai.epic.core.api.inventory.ItemKey>(plots.get() == null ? Set.of() : plots.get().reserved(actor));
            farm.addAll(this.secondJobTools(actor));
            if (privateStorage.get() != null) farm.addAll(privateStorage.get().reserved(actor));
            if (crafters.get() != null) farm.addAll(crafters.get().reservedInputs(actor));
            var smith = smelters.get();
            if (smith == null || smith.reservedOutput(actor).isEmpty()) { return farm; }
            var combined = new java.util.HashSet<>(farm);
            combined.addAll(smith.reservedOutput(actor));
            return Set.copyOf(combined);
        };
        this.gifts = new VillagerGifts(
            api.trades(), api.inventory(), this.workOutcomes, this.wishlists::wishes,
            reservedGoods,
            release,
            dispositions.forActors(directory::residentForActor, ai.epic.villagers.api.VillagerDisposition.GENEROSITY),
            this.activity
        );
        this.gifts.penRendezvous(api.navigation(), this.catalog);
        this.gifts.navigationEvidence(actor -> api.actors().activity(actor).value()
            .map(sample -> sample.navigation().map(id -> id.value().toString()).orElse("none"))
            .orElse("unavailable"));
        this.gleaning.storing(new VillagerGleaning.VillageGoods() {
            @Override
            public boolean takes(final VillagerResidentView view, final ai.epic.core.api.inventory.ItemKey item) {
                // Only what Core's catalog prices: rotten flesh and the like stay on the ground (Minds, 2026-11-12).
                if (VillagerRuntimeHost.this.catalog.features(view.villageKey(), ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE).isEmpty()
                    || values.now().filter(valuation -> valuation.priced(item)).isEmpty()) {
                    return false;
                }
                // Whether the chests have room is not known from chests not read: the item is left for now.
                final String group = ai.epic.villagers.economy.VillagerStorageCaps.group(item);
                return VillagerRuntimeHost.this.chestReads.ifRead(view.villageKey(), () ->
                    VillagerRuntimeHost.this.chestReads.contents(view.villageKey()).entrySet().stream()
                        .filter(held -> ai.epic.villagers.economy.VillagerStorageCaps.group(held.getKey()).equals(group))
                        .mapToInt(java.util.Map.Entry::getValue).sum() < economy.caps().cap(item));
            }

            @Override
            public java.util.Optional<ai.epic.core.api.WorldPosition> chest(final VillagerResidentView view) {
                return VillagerRuntimeHost.this.catalog.features(view.villageKey(), ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE).stream()
                    .min(java.util.Comparator.comparingDouble(chest -> view.position() == null ? 0.0D
                        : Math.hypot(chest.x() - view.position().getX(), chest.z() - view.position().getZ())))
                    .map(chest -> ai.epic.villagers.core.VillagerWorldPositions.blockCenter(view.world(), chest.x(), chest.y(), chest.z()));
            }
        });
        this.stock = new VillagerStorehouseStock(this.catalog, VillagerStorehouse.paper(), economy.caps(), this.activity);
        this.chestReads = new VillagerChestReads(this.catalog, VillagerStorehouse.paper(), Bukkit::getWorld, this.activity);
        this.crafting = new VillagerCrafting(
            api.inventory(),this.craftDispatch, api.worldActions(), api.capabilities(), this.workOutcomes, this.catalog,
            new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()), this.wishlists::wishes,
            release,
            java.time.Instant::now,
            this.activity,
            crafter -> this.stock.held(crafter.villageKey(), crafter.world(), VillagerStorehouseStock.COBBLESTONE, Bukkit.getCurrentTick())
                >= STONE_TOOL_COBBLESTONE
        );
        this.crafting.earlierCraftNeeds(this.wishlists::earlierCraftNeeds);
        this.crafting.busyBakerWishes(this.wishlists::observedRoleWishes);
        this.crafting.cakeMeals(this.wishlists::foodNeedsCovered);
        this.smelting = new VillagerSmelting(
            api.inventory(), api.worldActions(), api.capabilities(), this.workOutcomes, this.catalog,
            new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper(), VillagerWorkstationBlocks.FURNACE), this.wishlists::wishes,
            release,
            java.time.Instant::now, this.activity
        );
        this.smelting.availableInput(this.storehouse::hasAvailable);
        // A village whose chests are not all read is "not short": no ingot is smelted and no spare bucket made on a
        // count that leaves the unread chests out.
        this.smelting.stock((view, item) -> this.chestReads.notShort(view.villageKey(),
            () -> this.stock.held(view.villageKey(), view.world(), item, Bukkit.getCurrentTick())));
        // Meat is cooked only from chests all read, and only while nobody of the village is at the edge of starving.
        this.smelting.cooking((view, item) -> this.chestReads.whole(view.villageKey())
                ? this.stock.held(view.villageKey(), view.world(), item, Bukkit.getCurrentTick()) : 0,
            village -> {
                final Set<ActorId> atTheEdge = this.upkeep.atTheEdgeActorIds();
                return this.dutyCapture.residents().stream().noneMatch(view -> view.villageKey().equals(village)
                    && atTheEdge.contains(view.actorId()));
            });
        this.crafting.spareBucketStock((view, item) -> this.chestReads.notShort(view.villageKey(),
            () -> this.stock.held(view.villageKey(), view.world(), item, Bukkit.getCurrentTick())));
        this.crafting.chestsRead(village -> this.chestReads.whole(village));
        // A baker bakes spare wheat only from chests all read, and only while they have room for bread.
        this.crafting.surplusBread(
            (view, item) -> this.chestReads.whole(view.villageKey()) ? this.stock.held(view.villageKey(), view.world(), item, Bukkit.getCurrentTick()) : 0,
            view -> this.chestReads.whole(view.villageKey())
                && this.stock.accepts(view.villageKey(), view.world(), VillagerSurplusBread.BREAD, Bukkit.getCurrentTick()),
            this.wishlists::needsFood);
        this.smelting.furnaceSlots(VillagerSmelting.paperFurnaceSlots());
        this.smelting.durableCooking(new VillagerCookingJournal(database));
        this.smelting.directedHandovers(api.navigation(),this.gifts::canHandOverWorkpiece);
        this.storehouse.onWithdrawalStarted(this.smelting::ingredientFetch);
        smelters.set(this.smelting);
        crafters.set(this.crafting);
        this.guestBeds = new VillagerGuestBeds(new VillagerGuestBedStore(database), api.control(), api.inventory(), api.worldActions(),
            this.gatherBuildings, new VillagerGuestBedFloors(VillagerGuestBedFloors.paper()),
            () -> roster.all().stream().map(ai.epic.villagers.population.VillagerResident::identityId).collect(java.util.stream.Collectors.toSet()),
            release, java.time.Instant::now, this.activity);
        this.guestBedCrafting = new VillagerGuestBedCrafting(new VillagerGuestBedCraftProofs(database,this.activity), api.inventory(),this.craftDispatch, api.worldActions(), this.workOutcomes, this.catalog,
            new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()), this.guestBeds::placedSpare,
            village -> this.dutyCapture.residents().stream().filter(view -> view.villageKey().equals(village))
                .anyMatch(view -> this.wishlists.needsFood(view.actorId())),
            this.guestBeds::atHome, release, java.time.Instant::now, this.activity);
        // "Bread first": under the food cap a village's wheat goes to bread and spare straw beds wait;
        // a resident whose own bed is no home is a guest actually staying, and its village's beds are made as before.
        this.guestBedCrafting.breadFirst(view -> VillagerGuestBedCrafting.breadFirst(
            () -> this.dutyCapture.residents().stream().anyMatch(other -> other.villageKey().equals(view.villageKey())
                && this.rhythm.homeOf(other) == VillagerNightHomes.Home.NEEDS_GUEST),
            this.chestReads.whole(view.villageKey()),
            this.stock.accepts(view.villageKey(), view.world(), VillagerStorehouseStock.FOOD, Bukkit.getCurrentTick())));
        guestCrafters.set(this.guestBedCrafting);
        this.rhythm.guestSleep(this.guestBeds);
        // A wall builder's blocks stay in its pockets between steps (live 2026-11-30 on the test server: Oren put 14 of the 15
        // cobblestone handed to him for the wall into his own chest 98 seconds later). They are kept from storing only,
        // not added to reservedGoods, so they are still handed to whoever builds next.
        final java.util.function.Function<ActorId, Set<ai.epic.core.api.inventory.ItemKey>> wallBlocks =
            actor -> builders.get() == null ? Set.of() : builders.get().wallReserved(actor);
        this.crafting.keptFromIdleStoring(wallBlocks);
        this.personalStorage = new VillagerPersonalStorage(this.personalStorageClaims, database, api.inventory(), api.worldActions(),
            this.gatherBuildings, new VillagerPersonalStorageSites(VillagerPersonalStorageSites.paper()),
            actor -> { final var kept = new HashSet<>(reservedGoods.apply(actor)); kept.addAll(wallBlocks.apply(actor)); return kept; },
            this.wishlists::wishes, release, java.time.Instant::now, this.activity);
        privateStorage.set(this.personalStorage);
        this.construction = new VillagerConstruction(
            api, this.outcomes, this.workOutcomes, database,
            release,
            this.activity
        );
        // What an explosion empties inside a village is kept for its builders to mend.
        plugin.getServer().getPluginManager().registerEvents(
            new VillagerExplosionDamage(this.construction.groundDamage(), () -> this.capture.villages().values(), this.construction::damageFromMob,
                this.construction::doorBroken, this.construction::builtDamage), plugin);
        plugin.getServer().getPluginManager().registerEvents(new VillagerPlayerRepairEdits(
            () -> this.capture.villages().values(), this.construction::repairInterest, this.construction::playerEdited), plugin);
        builders.set(this.construction);
        // A builder's need for stone stands while a smelter has an order for it.
        this.construction.smelterOrders(this.smelting::ordered);
        this.construction.wallLabels(village -> villageNames.apply(village).map(name -> name + " (" + village + ")").orElse(village));
        this.construction.wallStock(this.chestReads::contents);
        this.crafting.penMaterialWishes(this.construction::penMaterialWishes);
        // Door blocks come before the ground (Minds for the maintainer, 2026-11-11): what residents still miss for their doors
        // stays in the chests, and crafters make door planks of a wood the village holds.
        this.construction.doorReserve(new VillagerRepairs.DoorReserve() {
            @Override
            public int missingDoorBlocks(final String villageKey) {
                return VillagerRuntimeHost.this.wishlists.missingDoorBlocks(villageKey, VillagerRuntimeHost.this.capture);
            }

            @Override
            public int stock(final String villageKey, final ai.epic.core.api.inventory.ItemKey item) {
                return VillagerRuntimeHost.this.chestReads.count(villageKey, item);
            }
        });
        this.crafting.orderStock(this.chestReads);
        this.doorBarricade = new VillagerDoorBarricade(api.worldActions(), api.inventory(), this.workOutcomes,
            this.gatherBuildings, java.time.Instant::now, this.activity, this.rally::stance, homeLights, VillagerShutDoors.paper(),
            village -> this.catalog.features(village, ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE).stream()
                .map(chest -> new int[] {chest.x(), chest.y(), chest.z()}).toList());
        // A block a village's plan records is its building's, never a barricade (live 2026-11-15: village 4's builders and its
        // barricade look undid each other's planks beside a door).
        this.doorBarricade.buildingsKeptUp(new VillagerBarricadeLedger.Structure() {
            @Override
            public boolean records(final java.util.UUID world, final int x, final int y, final int z) {
                return VillagerRuntimeHost.this.construction.villagePlans().recordsAnywhere(world, x, y, z);
            }

            @Override
            public void unrecord(final java.util.UUID world, final int x, final int y, final int z) {
                VillagerRuntimeHost.this.construction.villagePlans().unrecord(world, x, y, z);
            }
        });
        // One watch over the cells the repairs build and the barricades break, so neither undoes the other unseen.
        // A player's break or place in a barricade cell takes it off the record at once.
        plugin.getServer().getPluginManager().registerEvents(new VillagerBarricadeChanges(this.doorBarricade.ledger()), plugin);
        // A piece being recorded leaves out a barricade on record.
        this.construction.villagePlans().barricades(this.doorBarricade.ledger()::recorded);
        final VillagerCellChurn churn = new VillagerCellChurn(this.activity);
        this.doorBarricade.churn(churn);
        // A resident standing in the home doorway it is to barricade first steps further inside (Faye, 2026-11-29).
        this.doorBarricade.walks(api.navigation(), this.outcomes);
        this.construction.churn(churn);
        // Villages alarmed at the last stop start alarmed, until a pass has looked them over and seen nothing.
        this.stateDatabase = database;
        try {
            database.meta(ALARMED_AT_STOP).filter(kept -> !kept.isBlank()).ifPresent(kept -> {
                final Set<String> villages = Set.of(kept.split(","));
                this.alert.carryOver(villages, Bukkit.getCurrentTick());
                VillagerActivityLogger.plain(this.activity).info("Villages alarmed at the last stop start alarmed until looked over: "
                    + villages + ".");
            });
            // Read once: after a crash the next start must not carry the last clean stop's alarms, hours old
            // (villagers-review on f312e6af).
            database.meta(ALARMED_AT_STOP, "");
        } catch (java.io.IOException failure) {
            this.activity.warning("The villages alarmed at the last stop could not be read (" + failure.getMessage() + ").");
        }
        try {
            this.doorBarricade.keepBarricadesIn(database);
        } catch (java.io.IOException failure) {
            // Kept in memory for this run: a door read from the world after the next restart is on no record and stays.
            plugin.getLogger().warning("The barricades residents placed could not be read (" + failure.getMessage()
                + "); this run keeps them in memory only.");
        }
        // A bed retired as no home goes on joining its village's beds while it stands (villagers-review, 2026-11-15).
        VillagerStandingBeds standingBeds;
        try {
            standingBeds = VillagerStandingBeds.load(database, VillagerActivityLogger.plain(this.activity));
        } catch (java.io.IOException failure) {
            plugin.getLogger().warning("The beds that are no home could not be read (" + failure.getMessage()
                + "); this run keeps them in memory only.");
            standingBeds = VillagerStandingBeds.inMemory(VillagerActivityLogger.plain(this.activity));
        }
        replacements.stillStanding(standingBeds::keep);
        this.reconciler.chainWith(standingBeds);
        final VillagerDoorBarricade barricade = this.doorBarricade;
        this.rhythm.shutFirst(barricade::shutsFirst);
        this.guardPosts = new VillagerGuardPosts(
            api.navigation(), api.actors(), this.outcomes, this.gatherBuildings, this.ladderPrep::ready, this.activity,
            barricade);
        // A crossbow or a bow, with arrows to shoot: what a roof post needs (villagers-review on c36c1c66: a crossbow with
        // nothing to load is a sword guard on a roof again).
        this.guardPosts.shoots(actorId -> api.inventory().snapshot(actorId).value()
            .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts)
            .map(held -> (held.getOrDefault(new ai.epic.core.api.inventory.ItemKey("minecraft:crossbow"), 0) > 0
                || held.getOrDefault(new ai.epic.core.api.inventory.ItemKey("minecraft:bow"), 0) > 0)
                && held.getOrDefault(new ai.epic.core.api.inventory.ItemKey("minecraft:arrow"), 0) > 0)
            .orElse(false));
        this.shelter = new VillagerShelterCoordinator(
            api.perception(), api.navigation(), this.outcomes, resolver, this.rally::stance
        );
        this.shelter.cutOff(this.cutOff);
        this.shelter.digOut(new VillagerDigOutGoal(VillagerQuarrySites.paper()));
        this.farms = new VillagerFarmWorkCoordinator(
            api.worldActions(), api.inventory(), api.capabilities(),
            this.workOutcomes, new VillagerFarmPlotSurvey(), this.catalog, java.time.Instant::now,
            farmer -> !this.stock.accepts(farmer.villageKey(), farmer.world(), VillagerStorehouseStock.FOOD, Bukkit.getCurrentTick()),
            actorId -> this.endStroll(actorId, Bukkit.getCurrentTick()), this.activity
        );
        this.farms.physicalState(api.state());
        this.farms.bankNavigation(api.navigation());
        this.gleaning.reservedHarvest(this.farms::reservesHarvestDrop);
        this.cropDropTrace = new VillagerCropDropTrace(plugin,
            item -> this.farms.reservesHarvestDrop(item.getUniqueId()), this.activity, "Reserved crop");
        this.gleaning.reservedItems(() -> {
            final var reserved = new HashSet<>(this.doorBarricade.reservedItems());
            reserved.addAll(this.farms.reservedHarvestDrops());
            return reserved;
        });
        this.farmBuilding = new VillagerFarmBuilding(
            api.survey(), api.navigation(), this.outcomes, api.worldActions(), api.inventory(), this.workOutcomes,
            VillagerFarmPlotSteps.paper(), this.construction.walls()::plan, this.farms,
            new ai.epic.villagers.farm.VillagerFarmPlotStore(database),
            village -> village.world().getBiome(
                village.center().getBlockX(), village.center().getBlockY(), village.center().getBlockZ()
            ).getKey().toString(),
            release,
            java.time.Instant::now, this.activity
        );
        plots.set(this.farmBuilding);
        this.farmBuilding.waterPlaces().readGround(VillagerFarmWaterPlaces.paperGround());
        // A bucket in the chests, or three iron for one, raw or smelted: then a dry plot's farmer needs the bucket.
        final java.util.function.Predicate<VillagerResidentCapture.Village> bucketMeans = village -> {
            final long tick = Bukkit.getCurrentTick();
            final java.util.function.ToIntFunction<String> held = item ->
                this.stock.held(village.key(), village.world(), new ai.epic.core.api.inventory.ItemKey("minecraft:" + item), tick);
            return held.applyAsInt("bucket") + held.applyAsInt("water_bucket") > 0
                || held.applyAsInt("iron_ingot") + held.applyAsInt("raw_iron") >= 3;
        };
        this.farmBuilding.bucketMeans(bucketMeans);
        // A plot's frame goes by the exact item in the chests read now: the stock's count is of the whole storage group, so
        // acacia logs passed for the oak logs a plot waited on (live 2026-11-29 on the test server: Stonefield's plots waited two hours).
        this.farmBuilding.frameCounts(VillagerRuntimeHost.frameCounts(this.chestReads));
        this.bucketMeans = bucketMeans;
        this.savedTrees = new VillagerSavedTrees(api.survey(), this.activity, VillagerStumpStore.savedTrees(database));
        this.savedTrees.worldCurrent(world -> Bukkit.getWorld(world.getUID()) == world);
        final var playerSaplings = new VillagerPlayerSaplings(database, plugin.getLogger());
        plugin.getServer().getPluginManager().registerEvents(playerSaplings, plugin);
        this.forests = new VillagerForestWorkCoordinator(api,database,this.catalog,this.savedTrees::trees,this.savedTrees::facts,
            forester -> !this.stock.accepts(forester.villageKey(),forester.world(),VillagerStorehouseStock.LOG,Bukkit.getCurrentTick()),
            actorId -> this.endStroll(actorId,Bukkit.getCurrentTick()),this.activity,
            VillagerTreeRules.forVillages(this.construction, playerSaplings),
            (view,capture)->VillagerForestWorkCoordinator.needsLogsWithoutForester(view,capture,this.wishlists.wishes(view.actorId()).value().orElse(List.of())),
            this::replantAllowed,java.time.Instant::now);
        this.forests.logDemands(this.crafting::waitingLogDemand);
        // Crops above the fields' farmland and the saplings foresters planted, grown by Core's random ticks while no player
        // is near ("Crops near a village need to grow even without a player near"). The farmland is ticked
        // too, so it dries as vanilla's does where no water is near and a dry field grows at a dry field's rate
        // (villagers-review, 2026-11-15: farmland left wet by rain grew a dry plot about twice as fast). Never a player's own
        // planting (Minds, as director, the same day): a cell whose harvest Core refused player_placed is left to vanilla.
        this.naturalSpawning=new VillagerNaturalSpawning(api.naturalSpawns(),this.activity);
        final var boatMaterials=new VillagerCarriedBoatMaterials(coreApi.inventory(),api.inventory(),view->this.obligations.materialUseReadable()
            &&!this.craftDispatch.blocked(view.actorId())&&this.obligations.rows().stream().noneMatch(row->row.identityId().equals(view.resident().identityId())));
        this.boatTravel=new VillagerBoatTravel(api.navigation(),api.actors()::snapshot,directory::residentForActor,replacements::replacingCharacter,
            java.time.Instant::now,boatMaterials::allowed);
        final var carriedTasks=new VillagerCarriedBoatTasks(database);
        if(!carriedTasks.readable()){plugin.getLogger().warning("Carried GO_TO intent journal unavailable; loaded-boat/walking behavior remains, material permissions disabled.");}
        this.carriedNavigation=new VillagerCarriedBoatDispatch(carriedTasks,this.boatTravel,api.navigation(),java.time.Instant::now,
            owner->requestRegistry.live(new ai.epic.villagers.api.VillagerRequestId(owner)).isPresent());
        this.berries.onPlayerPlant(this.farms::playerPlant);
        this.growth = new VillagerUnattendedGrowth(api.worldActions(),
            village -> VillagerUnattendedGrowth.fieldCells(this.farms.growableFieldCells(village)),
            this.farmBuilding::growableBerryRows, playerSaplings::mayGrow,
            worldId -> java.util.Optional.ofNullable(Bukkit.getWorld(worldId))
                .map(world -> world.getGameRuleValue(org.bukkit.GameRules.RANDOM_TICK_SPEED)),
            VillagerUnattendedGrowth.poisson(new java.util.Random()), new VillagerGrowthStore(database), plugin.getLogger(),
            plugin.getConfig().getBoolean("growth.unattended-enabled", true));
        playerSaplings.onSeedEdit(this.growth::playerEditedSeed);
        this.forests.onPlanted(this.growth::planted);
        this.fishing = new VillagerFishing(api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, this.catalog,
            new VillagerFishingWaters(VillagerQuarrySites.paper()),
            fisher -> this.stock.accepts(fisher.villageKey(), fisher.world(), new ai.epic.core.api.inventory.ItemKey("minecraft:cod"),
                Bukkit.getCurrentTick()),
            org.bukkit.World::isThundering, actorId -> this.endStroll(actorId, Bukkit.getCurrentTick()), java.time.Instant::now,
            this.activity, plugin.getConfig().getBoolean("fishing.enabled", true));
        fishers.set(this.fishing);
        this.deadBushes = new VillagerPlantGathering(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, VillagerPlantGathering.Plant.DEAD_BUSH,
            VillagerPlantGathering.paper(), villageKey -> java.util.List.of(), release, java.time.Instant::now, this.activity);
        // The fisher with no rod breaks dead bushes while its village holds fewer sticks than a rod takes.
        final ai.epic.core.api.inventory.ItemKey stick = new ai.epic.core.api.inventory.ItemKey("minecraft:stick");
        this.deadBushes.gatherFor(view -> !this.fishing.wishes(view.actorId()).isEmpty()
            && this.chestReads.count(view.villageKey(), stick) + api.inventory().snapshot(view.actorId()).value()
                .map(snapshot -> snapshot.aggregateCounts().getOrDefault(stick, 0)).orElse(0) < 3);
        this.hay = new VillagerPlantGathering(api.worldActions(),api.inventory(),api.capabilities(),this.workOutcomes,
            VillagerPlantGathering.Plant.HAY,VillagerHayStacks.plants(), village -> List.of(),release,
            java.time.Instant::now,this.activity);
        this.hay.gatherFor(this::needsVillageHay);
        this.cobwebs = new VillagerPlantGathering(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, VillagerPlantGathering.Plant.COBWEB,
            VillagerPlantGathering.paper(), villageKey -> java.util.List.of(), release, java.time.Instant::now, this.activity);
        // A farmer's lead and a fisher's rod both reach the existing protected string gatherers.
        final ai.epic.core.api.inventory.ItemKey string = new ai.epic.core.api.inventory.ItemKey("minecraft:string");
        for (var gathering : List.of(this.seeds, this.berries, this.deadBushes, this.cobwebs)) gathering.farSurvey(this.farPlants);
        this.gatherString = view -> {
            final var village = view.villageKey();
            return needsGatheredString(this.fishing.wantsRod(village), this.construction.penAwaitsLead(village),
                this.chestReads.countAtVillageLevel(view, string));
        };
        this.cobwebs.gatherFor(this.gatherString);
        // Flowers for a dye a crafter waits on, picked by that crafter; vines for a repair or a crafter's mossy cobblestone,
        // cut by a resident carrying shears. Both outside the village's houses and gardens ("Vanilla way").
        this.flowers = new VillagerPlantGathering(api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes,
            VillagerPlantGathering.Plant.FLOWER, VillagerPlantGathering.outside(VillagerPlantGathering.paper(), VILLAGE_PLANTS_KEPT_BLOCKS),
            villageKey -> List.of(), release, java.time.Instant::now, this.activity);
        this.flowers.gatherFor(view -> this.waitsOn(view.actorId(), VillagerPlantGathering.Plant.FLOWER.blocks()));
        this.vines = new VillagerPlantGathering(api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes,
            VillagerPlantGathering.Plant.VINE, VillagerPlantGathering.outside(VillagerPlantGathering.vines(), VILLAGE_PLANTS_KEPT_BLOCKS),
            villageKey -> List.of(), release, java.time.Instant::now, this.activity);
        this.vines.gatherFor(view -> this.construction.repairs().shortItems(view.villageKey())
                .contains(new ai.epic.core.api.inventory.ItemKey("minecraft:vine"))
            || this.dutyCapture.residents().stream().anyMatch(other -> other.villageKey().equals(view.villageKey())
                && this.waitsOn(other.actorId(), VillagerPlantGathering.Plant.VINE.blocks())));
        // The same gatherer may go into a cave near home for a web, by day, lit, unwatched by hostiles, and walked back.
        this.caveCobwebs = new VillagerCaveCobwebs(api.navigation(), api.worldActions(), api.inventory(), api.perception(), api.survey(),
            this.outcomes, this.workOutcomes, this.caveScan,
            (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4) ? java.util.OptionalInt.of(world.getBlockAt(x, y, z).getLightLevel())
                : java.util.OptionalInt.empty(), java.time.Instant::now, this.activity);
        this.caveCobwebs.gatherFor(this.gatherString);
        this.forests.woodsRead(this.savedTrees::read);
        this.forests.treeReach(this.savedTrees::reach);
        this.forests.widerWoods(this.savedTrees::requestWiderWoods);
        // The quarry reads its next cell from the chunk's save when nobody has it loaded: the quarry lies beyond the wall, and
        // a miner waiting at home for that chunk to load never went (live 2026-11-15: four miners idle on an unloaded cell).
        this.pitGround = new VillagerSavedGround(api.survey(), VillagerQuarrySites.paper());
        this.pitGround.say(this.activity::info);
        this.forests.yieldSurveyReads(this.pitGround::waiting);
        this.houseGaps = new VillagerHouseGaps(api.survey(), VillagerHouseGaps.of(this.construction.villagePlans()),
            this.gatherBuildings::surveyed, this.activity);
        // A crafter makes what a repair waits on for the chests, its builders asleep or not.
        this.crafting.repairStock(this.construction.repairs()::shortItems,
            (view, item) -> this.stock.held(view.villageKey(), view.world(), item, Bukkit.getCurrentTick()));
        this.quarry = new VillagerQuarry(
            api.navigation(), this.outcomes,
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, this.catalog, this.stock,
            new VillagerQuarrySites(this.pitGround),
            new ai.epic.villagers.mining.VillagerQuarryStore(database),
            village -> this.construction.walls().plan(village),
            release,
            economy.blocksPerDay(), java.time.Instant::now, this.activity
        );
        miners.set(this.quarry);
        this.fieldDays = new VillagerFieldDays(this.farms::fields, VillagerFieldDays.paper(), this.farmBuilding::plotCounts,
            village -> villageNames.apply(village).map(name -> name + " (" + village + ")").orElse(village), this.activity);
        this.seeds.seedFor(view -> this.farms.unplanted(view.villageKey(), view.world()));
        this.farms.onSessionEnd((village, counts) -> this.fieldDays.worked(village, counts[0], counts[1], counts[2]));
        this.crafting.onBread(this.fieldDays::baked);
        this.callHome.standAsideFor(view -> this.quarry.stairBroken(view.villageKey(), view.world()));
        this.dirtFoodWork = new VillagerDirtFoodWork(this.farmBuilding::plotToTill, this.stock, () -> this.dutyCapture,
            Bukkit::getCurrentTick, this.activity);
        this.crafting.dirtFoodWork(this.dirtFoodWork::waitsOnDirt);
        // A miner that left a web can request a sword while its village is short of string for a rod or lead.
        final ai.epic.core.api.inventory.ItemKey stringItem = new ai.epic.core.api.inventory.ItemKey("minecraft:string");
        this.quarry.swordForWebsWhere(villageKey -> java.util.Optional.ofNullable(this.dutyCapture.villages().get(villageKey))
            .map(village -> needsGatheredString(this.fishing.wantsRod(villageKey), this.construction.penAwaitsLead(villageKey),
                this.stock.held(villageKey, village.world(), stringItem, Bukkit.getCurrentTick())))
            .orElse(false));
        // A quarry dug to its stair's bottom digs an iron branch while the village wants iron, or goods made from it, and the
        // chests hold none ("Miners seek ore").
        final java.util.function.Predicate<String> wantsIron = villageKey -> java.util.Optional.ofNullable(this.dutyCapture.villages().get(villageKey))
            .map(village -> VillagerIronWant.wanted(this.dutyCapture.residents().stream()
                    .filter(view -> villageKey.equals(view.villageKey()))
                    .flatMap(view -> this.wishlists.wishes(view.actorId()).value().orElse(List.of()).stream()),
                item -> this.stock.held(villageKey, village.world(), item, Bukkit.getCurrentTick())))
            .orElse(false);
        this.quarry.ironBranchWhere(wantsIron);
        // Mountain first, y 16 fallback: while iron is wanted the miner walks to a tunnel in high ground
        // within 512 blocks, stays in it overnight with its mouth shut, and is home to store in the morning; the quarry
        // stores what it brought, and the daily rhythm leaves it away.
        // Mountain first: setting out takes the miner off a quarry or dirt pit step too (live 2026-11-30 on the test server: a village
        // with its site found waited "no miner is awake, free and fed" while its quarry kept the miner).
        final java.util.concurrent.atomic.AtomicReference<VillagerDirtPit> mountainPits = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.function.Consumer<ActorId> mountainRelease = actorId -> {
            release.accept(actorId);
            this.quarry.preempt(actorId, Bukkit.getCurrentTick());
            if (mountainPits.get() != null) {
                mountainPits.get().preempt(actorId, Bukkit.getCurrentTick());
            }
        };
        this.mountain = new VillagerMountainIron(new VillagerMountainWalks(api.navigation(), this.outcomes, mountainRelease),
            new VillagerMountainMiners(api.inventory(), api.capabilities()), new VillagerMountainTunnel(api.worldActions(), api.inventory(), this.workOutcomes, this.pitGround,
                economy.blocksPerDay(), java.time.Instant::now, this.activity),
            new VillagerMountainSites(api.survey()), new ai.epic.villagers.mining.VillagerMountainTripStore(database), this.activity);
        mountainMiners.set(this.mountain);
        this.mountain.wantsIron(wantsIron);
        this.mountain.mustEat(actorId -> this.upkeep.starvingActorIds().contains(actorId) || this.upkeep.atTheEdgeActorIds().contains(actorId));
        // A miner Core's reflexes take in a cave was attacked there: it runs back and blocks the tunnel.
        this.mountain.attacked(actorId -> this.episodes.episode(actorId).isPresent());
        this.quarry.storesOnly(this.mountain::storing);
        this.rhythm.away(this.mountain::away);
        // The pits are the dirt pit's, made next with this keep-clear rule: read through a reference set once it is made.
        final java.util.concurrent.atomic.AtomicReference<VillagerDirtPit> pitsLater = new java.util.concurrent.atomic.AtomicReference<>();
        this.keepClear = new VillagerKeepClear(this.gatherBuildings::surveyed, () -> this.dutyCapture, this.catalog,
            this.farmBuilding::plotBoxes, village -> this.quarry.quarries(village),
            village -> pitsLater.get().pits().getOrDefault(village, List.of()), village -> this.construction.walls().plan(village));
        this.keepClear.animalPens(this.construction::penBoxes);
        this.crafting.haySite(view -> VillagerHayStacks.placement(view,this.keepClear.ofGardens(view.villageKey())));
        this.keepClear.recordedPaths(village -> this.construction.villagePlans().plan(village));
        this.keepClear.replantRecords(()->this.construction.villagePlans().knownPlans(),
            ()->this.construction.replantRecordsReadable()&&this.farmBuilding.recordsReadable());
        this.keepClear.replantWalls(this.construction::observedWallBoundary);
        final var penSites=new VillagerAnimalPenSites(VillagerQuarrySites.paper());
        final var penPlans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),penSites,village->{
            final var reserved=this.keepClear.ofGardens(village);
            final var fields=this.farms.knownFieldCells(village);
            return (x,z)->reserved.test(x,z) || fields.stream().anyMatch(cell->cell.x()==x && cell.z()==z);
        },
            village->village.world().getBiome(village.center().getBlockX(),village.center().getBlockY(),village.center().getBlockZ()).getKey().toString(),this.activity);
        final var penBuilding=new VillagerAnimalPenBuilding(penPlans,penSites,
            api.worldActions(),api.inventory(),api.capabilities(),VillagerAnimalPenBuilding.paper(),
            ()->roster.all().stream().map(ai.epic.villagers.population.VillagerResident::identityId).collect(java.util.stream.Collectors.toSet()),
            release,java.time.Instant::now,this.activity);
        this.construction.animalPens(settings.livestockWork(),penPlans,penBuilding);
        this.construction.penStocking(new VillagerPenStocking(penPlans,penBuilding,new VillagerPenStockingStore(database),api,
            new VillagerHerdSurvey(),VillagerAnimalPenBuilding.paper(),release,java.time.Instant::now,this.activity));
        this.farmBuilding.reservedByPens(this.construction::penReservedColumns);
        // A built plot's frame a mob removed is framed again by the plots' owner ("All the village built").
        this.construction.plotFrames(this.farmBuilding::framesDamaged);
        this.dirtPit = new VillagerDirtPit(
            api.worldActions(), api.inventory(), api.capabilities(), this.workOutcomes, this.catalog, this.stock,
            new VillagerDirtPitSites(this.pitGround), VillagerQuarrySites.paper(),
            new ai.epic.villagers.mining.VillagerDirtPitStore(database), api.survey(),
            village -> this.construction.walls().plan(village), this.keepClear::ofPits, release, java.time.Instant::now, this.activity
        );
        mountainPits.set(this.dirtPit);
        this.dirtPit.repairLoad(this.construction::reservedGround);
        this.dirtPit.quarrySessions(this.quarry::sessionActorIds);
        // A pit's next cell is often not loaded, the pit lying beyond the houses: its digger is walked there.
        this.dirtPit.navigation(api.navigation());
        diggers.set(this.dirtPit);
        pitsLater.set(this.dirtPit);
        // A village whose quarry is spent moves it to a new site, kept clear of what its pits keep clear of and of the
        // pits themselves, inside its height band, and asked of Core's block log (Minds, as director, 2026-11-15).
        this.quarry.resiting(new VillagerQuarryResiting(api.survey(), new VillagerQuarrySites(this.pitGround), village -> {
            final List<int[]> boxes = new java.util.ArrayList<>(this.keepClear.ofPits(village));
            this.dirtPit.pits().getOrDefault(village, List.of()).forEach(pit -> boxes.add(new int[] {pit.x() - 1, pit.z() - 1,
                pit.x() + ai.epic.villagers.mining.VillagerDirtPitLayout.SIDE, pit.z() + ai.epic.villagers.mining.VillagerDirtPitLayout.SIDE}));
            return boxes;
        }, village -> this.construction.walls().plan(village), this.activity));
        this.pitExit = new VillagerPitExit(api.navigation(), this.outcomes, this.dirtPit::pits, VillagerQuarrySites.paper(),
            java.time.Instant::now, this.activity);
        this.hillErrands = new VillagerHillErrands(this.activity);
        this.edgeStandIns = new VillagerEdgeStandIns(this.activity);
        this.famineHunt = new VillagerFamineHunt(api.control(), api.perception(),
            () -> penPlans.readable() ? java.util.Optional.of(penPlans.all()) : java.util.Optional.empty(), this.activity);
        this.stringHunt = new VillagerStringHunt(api.control(), api.perception(), api.inventory(), this.activity);
        this.guardResponse.ignoreThreatEpisode(this.stringHunt::ownsEpisode);
        this.hillHarvest = new VillagerHillHarvestStore(api.inventory(), this.workOutcomes, this.catalog, this::releaseForHarvest, this.activity);
        this.gardens = new VillagerGardens(VillagerQuarrySites.paper(), this.activity);
        final ai.epic.villagers.farm.VillagerGardenPlanStore gardenPlans = new ai.epic.villagers.farm.VillagerGardenPlanStore(database);
        try {
            this.gardens.keep(gardenPlans.load(), (village, plan) -> {
                try {
                    gardenPlans.save(village, plan);
                } catch (java.io.IOException failure) {
                    this.activity.warning("Garden plan of village " + village + " not kept (" + failure.getMessage() + "); it is read again after a restart.");
                }
            });
        } catch (java.io.IOException failure) {
            this.activity.warning("Garden plans not read (" + failure.getMessage() + "); each village's ground is read again.");
        }
        this.gardenTilling = new VillagerGardenTilling(api.worldActions(), api.navigation(), this.outcomes, api.inventory(), this.workOutcomes, VillagerQuarrySites.paper()::key,
            release, java.time.Instant::now, this.activity);
        gardenWishes.set(this.gardenTilling::wishes);
        this.hoeWishes = new VillagerHoeWishes(this.farms, this.farmBuilding, actorId -> api.inventory().snapshot(actorId).value()
            .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts).orElse(Map.of()));
        hoeWishes.set(this.hoeWishes);
        // A garden's water is placed from the village's own bucket, as a dry plot's is.
        this.gardenTilling.placeWater(VillagerFarmPlotSteps.paper(), this.bucketMeans);
        this.leafEscape = new VillagerLeafEscape(api.worldActions(), this.workOutcomes, VillagerQuarrySites.paper()::key,
            java.time.Instant::now, this.activity);
        // Its lines are findings, said whether or not activity lines are on.
        this.harmfulGround = new VillagerHarmfulGround(api.navigation(), VillagerQuarrySites.paper(), VillagerActivityLogger.plain(this.activity));
        this.trapped = new VillagerTrappedBodies(
            actorId -> api.state().physical(actorId).value().map(ai.epic.core.api.state.PhysicalStateSnapshot::pose), this.activity);
        this.perchExit = new VillagerPerchExit(api.navigation(), this.outcomes, VillagerQuarrySites.paper()::key,
            actorId -> api.state().physical(actorId).value().map(body -> java.util.OptionalDouble.of(body.health()))
                .orElse(java.util.OptionalDouble.empty()),
            actorId -> api.state().physical(actorId).value().map(ai.epic.core.api.state.PhysicalStateSnapshot::pose),
            // Core refuses a drop that would leave a body at or below its retreat health, the threat response's fraction.
            view -> ai.epic.villagers.behavior.VillagerConductPolicy.threatResponse(view.professionId()).retreatHealthFraction()
                * api.state().physical(view.actorId()).value().map(ai.epic.core.api.state.PhysicalStateSnapshot::maximumHealth).orElse(20.0D),
            actorId -> api.inventory().snapshot(actorId).value().map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts).orElse(Map.of()),
            java.time.Instant::now, this.activity);
        // A village's excavations remain outside its repair work, including later mob damage in a pit.
        this.construction.groundDamage().ignoring(this.dirtPit::contains);
        this.herds = new VillagerHerdWorkCoordinator(
            settings.livestockWork(), api.control(), api.inventory(), api.capabilities(),
            this.workOutcomes, new VillagerHerdSurvey(), this.catalog
        );
        this.herds.farmerPens(this.construction::breedingPens);
        this.herds.mountReads(animal -> api.control().horseSnapshot(animal).value());
        this.herds.dropOrigins(actor -> api.perception().scene(actor).value().map(scene -> scene.entities()).orElseGet(List::of));
        plugin.getServer().getPluginManager().registerEvents(this.herds, plugin);
        this.herds.cullingAllowed(view->!this.upkeep.atTheEdgeActorIds().contains(view.actorId())
            &&!this.alert.alarmedVillages().contains(view.villageKey()));
        this.crafting.hayFeed(this.herds::wantsHayFeed);
        herders.set(this.herds);
        this.livestockWork=settings.livestockWork();
        this.mounts=new VillagerMountTaming(api.control(),api.inventory(),VillagerMountSurvey.paper(),
            village->this.dutyCapture.residents().stream().filter(view->view.villageKey().equals(village))
                .anyMatch(view->this.wishlists.wishes(view.actorId()).value().map(wishes->wishes.stream()
                    .anyMatch(wish->wish.kind()==ai.epic.villagers.api.VillagerWishKind.NEED
                        && wish.purpose()==ai.epic.villagers.api.VillagerWishPurpose.FOOD && wish.missing()>0)).orElse(true)),
            this::releaseForHarvest,this.activity,database,
            actor->api.actors().activity(actor).value().map(actual->actual.entityInteraction().isPresent()));
        this.saddling=new VillagerHorseSaddling(api.control(),api.inventory(),VillagerMountSurvey.paper(),VillagerHorseSaddling.paper(),
            this::releaseForHarvest,plugin.getLogger());
        saddlers.set(this.saddling);
        this.mounts.pens(this.construction::breedingPens);
        this.saddling.pens(this.construction::breedingPens);
        this.facing = new VillagerEngagementFacing(api.control(), api.capabilities());
        this.labels = new VillagerLabelSync(api.mannequins(), presentation, labelPreferences);
        this.speech = new VillagerSpeech(api.mannequins(), api.control(),api.actors(),
            actor->roster.all().stream().filter(resident->resident.actorId().equals(actor))
                .filter(resident->!replacements.replacingCharacter(resident.bedSlotKey()))
                .map(ai.epic.villagers.population.VillagerResident::identityId).findFirst(), java.time.Instant::now);
        this.calls = new VillagerDangerCalls(this.speech);
        this.guardAreas = new VillagerGuardAreas(api.actors());
        this.homes = new VillagerHomeClaims(api.actors(), this.activity);
        defence.bind(new VillagerCaptureLookout(
            () -> this.dutyCapture, api.perception(), this.speech, this.watch, Bukkit::getCurrentTick,
            VillagerCaptureLookout::tellOnline, warnings
        ));
        this.replacements = java.util.Objects.requireNonNull(replacements, "replacements");
        // A replacement waits while its bed's house is open: no closed room of Core's survey holds the bed (none is known
        // before the survey), and the plan records blocks gone from that house ("Hold until closed").
        replacements.openHouse((village, bed) -> this.openHouse(village, bed.bedX(), bed.bedY(), bed.bedZ()));
        // Meanwhile it arrives inside the village's gather building, a closed one Core surveyed, as a guest.
        replacements.shelter(village -> this.gatherBuildings.building(village)
            .flatMap(building -> building.stances().stream().findFirst()));
        // Nor at night, when a replacement would wake into a dark, maybe zombie-held home (live 2026-10-28).
        replacements.holdDuringRaid((village, world, homes) -> {
            if (!this.raids.atReplacement(world, homes)) {
                return false;
            }
            this.alert.observedReplacementRaid(village, Bukkit.getCurrentTick());
            return true;
        });
        replacements.holdWhileAlarmed(village -> this.alert.holdsReplacement(village, Bukkit.getCurrentTick()) || java.util.Optional.ofNullable(
            this.capture.villages().get(village)).map(found -> VillagerGuardGear.dark(found.world())).orElse(false));
        this.deathPlaces = new VillagerDeathPlaces(api.perception()::scene,
            new ai.epic.villagers.population.VillagerDeathPlaceStore(database), plugin.getLogger());
        replacements.holdUnsafePlaces(this.deathPlaces::holds);
        this.errandHolds = new VillagerErrandHolds(database, api.perception()::visibleEntities, api.perception()::sightLine, this.activity);
        // A miner's replacement pending at a bed of the village: no stand-in takes the quarry or the pit meanwhile.
        final java.util.function.Predicate<String> minerComing = village -> java.util.Optional.ofNullable(this.capture.villages().get(village))
            .map(found -> replacements.pendingDebts().stream().anyMatch(debt -> "miner".equals(debt.owner().professionId())
                && debt.owner().worldUuid().equals(found.world().getUID())
                && Math.hypot(debt.owner().bedX() - found.center().getX(), debt.owner().bedZ() - found.center().getZ())
                    <= found.defendedArea().radiusBlocks() + 32.0D))
            .orElse(false);
        this.quarry.holdStandIns(minerComing);
        // An awake resident can visit a home with an overdue replacement; admission also works without a witness.
        this.bedside = new VillagerBedsideWalks(api.navigation(), this.outcomes,
            () -> VillagerBedsideWalks.dueBeds(replacements.pendingDebts(), System.currentTimeMillis(), Bukkit::getWorld),
            this::releaseForHarvest, this.activity);
        this.bedside.defendedArea(this.farmBuilding::reach);
        // A village's farmers stay at their plot and fields while it has a plot to build or a resident starving (Minds, as
        // director, 2026-11-15): repairs, and the chest trips they ask, go to residents who do not farm.
        this.hungryFarmers = () -> {
            final Set<String> hungryVillages = this.dutyCapture.residents().stream()
                .filter(view -> this.upkeep.starvingActorIds().contains(view.actorId()) || this.upkeep.atTheEdgeActorIds().contains(view.actorId()))
                .map(VillagerResidentView::villageKey).collect(java.util.stream.Collectors.toSet());
            return this.dutyCapture.residents().stream()
                .filter(view -> hungryVillages.contains(view.villageKey()) && VillagerFarmWorkCoordinator.farms(view, this.dutyCapture))
                .map(VillagerResidentView::actorId).collect(java.util.stream.Collectors.toUnmodifiableSet());
        };
        this.construction.penFoodFirst(hungryFarmers);
        this.construction.farmersFirst(() -> union(this.farmBuilding.plotFarmers(this.dutyCapture), hungryFarmers.get()));
        this.dirtPit.holdStandIns(minerComing);
        // Sand or gravel a village's repairs wait on is dug from a pit of its own ("Dig them naturally").
        this.dirtPit.wantedGround(village -> this.construction.repairs().shortItems(village).stream()
            .filter(item -> item.value().equals("minecraft:sand") || item.value().equals("minecraft:gravel")).findFirst());
        this.population = java.util.Objects.requireNonNull(population, "population");
        this.engagements = java.util.Objects.requireNonNull(engagements, "engagements");
        this.talkEndings = new VillagerTalkEndings(this.engagements, actorId -> api.inventory().snapshot(actorId).value()
            .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts).orElse(Map.of()),
            VillagerActivityLogger.plain(this.activity));
        this.activityReporter = new VillagerActivityReporter(
            () -> this.reconciler.interactions(this.dutyCapture), directory, engagements, this.guards, this.roam, this.rhythm,
            this.episodes, this.shelter, this::working, replacements::replacingCharacter
        );
        this.policyActivities = new VillagerPolicyActivities(
            actor -> roster.all().stream().filter(resident -> resident.actorId().equals(actor)).findFirst(),
            api.actors(), replacements::replacingCharacter, () -> Bukkit.getCurrentTick()
        );
        this.requests = VillagerResidentRequests.paper(api, requestRegistry, requestSettings, this.outcomes, this.workOutcomes,
            new VillagerRequestPlaces(this.catalog, resolver), () -> this.reconciler.interactions(this.dutyCapture), this.activityReporter, engagements,
            // Its walk home holds no resident from a request, which ends it as it ends leisure ("Anything
            // while awake"); the rhythm walks it home again once the request is over.
            this.alert::alarmedVillages, () -> busyForRequests(this.driven, this.rhythm.walkingHome()),
            dispositions::of, values, this.activity);
        // A resident lying in a bed is woken before a request walks it: Core plans a sleeper's walk from the bed.
        this.requests.standUpFirst(this.rhythm::standUp);
        this.requests.approvals(this.stateDatabase,api.actors());
        this.requests.obligations(this.obligations, this.obligationReads,
            identity -> directory.residents().stream().filter(resident -> resident.identityId().equals(identity)).findFirst()
                .map(resident -> resident.actorId()));
        // A hire ends at the hunger edge (API 3.6): nobody works at the edge.
        this.requests.hunger(this.upkeep);
        this.requests.carriedNavigation(this.carriedNavigation);
        // A resident held only by its starving may still hand back what it owes a player: it may be the only food it carries.
        this.requests.handBackBusy(() -> this.drivenButStarving);
        // Core's eating reflex eats during requests too (core-opus, 2026-11-15): the food a resident owes a player is
        // reserved on its body, set on every ledger change and checked again on the body a park or replacement gives.
        // Each body's reserve is set against Core's stored one, so a restart or a refused send leaves none stale; at the
        // hunger edge it is dropped so the body may eat ("Resident may eat at the edge").
        this.foodReserves = new VillagerFoodReserves(this.obligations, Set.copyOf(ai.epic.villagers.role.VillagerNeedsPolicy.FOODS),
            () -> {
                final Map<java.util.UUID, ActorId> bodies = new java.util.HashMap<>();
                directory.residents().forEach(resident -> bodies.put(resident.identityId(), resident.actorId()));
                return bodies;
            },
            actor -> api.actors().foodReserve(actor),
            (actor, reserve) -> api.actors().setFoodReserve(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, actor, reserve).succeeded(),
            actor -> this.upkeep.atTheEdgeActorIds().contains(actor) || this.upkeep.atTheEdgeByFood(actor), activity);
        // An unarmed guard shelters at home until it has a weapon; an alarm does not call it out of its bed.
        this.alert.keptHome(this.reconciler::shelteringUnarmed);
        this.storehouse.supplyShelteredGuards(this.reconciler::shelteringUnarmed);
        this.encounters = new VillagerResidentEncounters(
            engagements, dispositions.forActors(directory::residentForActor, ai.epic.villagers.api.VillagerDisposition.SOCIABILITY),
            view -> VillagerResidentDirectory.providerEntityId(view.snapshot()), (village, point) -> this.gatherBuildings.atGatheringPlace(this.catalog, village, point), this::playerHears,
            () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble(), this.activity
        );
        this.encounters.guestPresence(this::hearsOriginalPair);
        this.gifts.onHandedOver((giver, receiver) -> this.encounters.handedOver(giver, receiver, Bukkit.getCurrentTick()));
        this.gifts.onUnreachable(this.perchExit::unreachable);
        this.leisure = new VillagerLeisure(api.navigation(), api.perception(), this.outcomes, this.catalog,
            villageKey -> java.util.Optional.ofNullable(this.dutyCapture.villages().get(villageKey))
                .flatMap(village -> this.fishing.bank(villageKey, village.world())),
            VillagerQuarrySites.paper(), () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble(), this.activity);
        this.leisure.diligence(identity->dispositions.of(identity).value(ai.epic.villagers.api.VillagerDisposition.DILIGENCE));
        this.leisure.onVisit((visitor, visited) -> this.encounters.visited(visitor, visited, Bukkit.getCurrentTick()));
        this.fishing.pastimeFishers(view -> this.leisure.likes(view, ai.epic.villagers.api.VillagerPastime.FISHING));
        // The storehouse and the hand-overs may reach one on a break for hunger, but only with food (one at the
        // edge stops and waits; nothing starts a walk for it but the call home and food reaching it).
        final java.util.function.Predicate<ActorId> onAHungerBreak = actorId -> this.upkeep.eatingActorIds().contains(actorId)
            || this.upkeep.atTheEdgeActorIds().contains(actorId);
        this.gifts.foodOnlyFor(onAHungerBreak);
        this.storehouse.foodOnlyFor(onAHungerBreak);
        this.storehouse.buildingOnSite(this.farmBuilding::buildingOnSite);
        // Short of the edge one on a hunger break may fetch its own food work (Minds, 2026-11-13): a farmer's hoe, the
        // materials of a hoe or bread it makes. A want waits for the crafters' first look after a start.
        this.storehouse.foodWorkFor(actorId -> this.upkeep.atTheEdgeActorIds().contains(actorId),
            (actorId, wish) -> VillagerCraftingRules.hoe(wish) || this.crafting.foodWorkMaterial(actorId, wish));
        this.gifts.firstNeeds(this.crafting::firstNeedMaterial);
        this.gifts.foodWorkFor(actorId -> this.upkeep.atTheEdgeActorIds().contains(actorId),
            (actorId, wish) -> VillagerCraftingRules.hoe(wish) || this.crafting.foodWorkMaterial(actorId, wish));
        this.storehouse.wantsAfter(this.crafting::ordersTaken);
        // A village whose every crafter is at the edge has one resident make its hoe.
        this.crafting.edge(actorId -> this.upkeep.atTheEdgeActorIds().contains(actorId));
        // A crafter on its way to a chest for its order's material is making progress.
        this.crafting.fetching(this.storehouse::fetching);
        // Nobody is walked onto a field to be handed or sold something: the crops would be trodden.
        final java.util.function.Predicate<VillagerResidentView> onAField = view -> view.position() != null && view.world() != null
            && view.world().isChunkLoaded(view.position().getBlockX() >> 4, view.position().getBlockZ() >> 4)
            && VillagerGleaning.onAField(view.world(), ai.epic.villagers.core.VillagerWorldPositions.of(view.position()));
        this.gifts.keepOffFields(onAField, actorId -> this.upkeep.atTheEdgeActorIds().contains(actorId)
            || this.upkeep.starvingActorIds().contains(actorId));
        final java.util.concurrent.atomic.AtomicReference<VillagerTravellingTraders> tradersLater = new java.util.concurrent.atomic.AtomicReference<>();
        // Gear a crafter made for a named guard is that guard's ("Night guards first"): no trade sells it.
        // The hand-overs keep the plain reservation, since they are what gives it to that guard.
        final java.util.function.Function<ActorId, Set<ai.epic.core.api.inventory.ItemKey>> tradeReserved = actor -> {
            final Set<ai.epic.core.api.inventory.ItemKey> held = new HashSet<>(reservedGoods.apply(actor));
            held.addAll(this.crafting.madeGear(actor));
            return held;
        };
        this.neighbourTrades = new VillagerNeighbourTrades(
            api.navigation(), this.outcomes, api.trades(), this.workOutcomes, api.inventory(),
            // A visiting trader shops for its village; everyone else trades by its own wishes.
            actorId -> tradersLater.get() == null ? this.wishlists.wishes(actorId)
                : tradersLater.get().shopping(actorId).map(ApiResult::success).orElseGet(() -> this.wishlists.wishes(actorId)),
            tradeReserved, release, dispositions::of,
            new VillagerTradeAppraiser(values::now),
            this.encounters, engagements, this.activity
        );
        this.neighbourTrades.keepOffFields(onAField);
        this.gifts.madeFor(this.crafting::madeFor);
        // "Night guards first": gear made for a guard goes to that guard, by hand or from the chest.
        this.gifts.madeForAnother(this.crafting::madeForAnother);
        this.storehouse.madeGear(this.crafting.madeGearShelf());
        this.crafting.pickaxeSupply((giver, receiver, wish) ->
            this.gifts.canGiveTool(giver, receiver, wish) || this.neighbourTrades.canBuyTool(giver, receiver, wish));
        final ai.epic.villagers.population.VillagerTraderTripStore trips = new ai.epic.villagers.population.VillagerTraderTripStore(database);
        try {
            trips.load();
        } catch (java.io.IOException failure) {
            plugin.getLogger().warning("Trader trips not read (" + failure.getMessage() + "); a trader away at the last stop is not followed.");
        }
        this.traders = new VillagerTravellingTraders(
            api.navigation(), api.inventory(), this.workOutcomes, this.catalog, VillagerStorehouse.paper(),
            item -> VillagerTraderRule.keeps(item, economy.caps().cap(item)),
            // Core's value per item, 0 for one it does not price and for every item while the economy cannot be read, so
            // no trader plans buying then.
            item -> values.now().stream().mapToDouble(valuation -> valuation.perItem(item).orElse(0.0D)).findFirst().orElse(0.0D),
            economy.caps()::over,
            this.wishlists::wishes, engagements,
            actorId -> directory.residentForActor(actorId).map(ai.epic.villagers.population.VillagerResident::identityId), trips,
            village -> villageNames.apply(village).map(name -> name + " (" + village + ")").orElse(village), this.activity
        );
        // A trip is planned by what a host's residents would really sell: the trade's own reservation applies.
        this.traders.reserved(tradeReserved);
        // Hunger weighs in every trade and deal ("A starving villager should value food over emeralds or other
        // items in a trade or deal"); hungry is food at six or less, or the edge.
        final java.util.function.Predicate<ActorId> hungry = actorId -> this.upkeep.lowOnFood(actorId)
            || this.upkeep.atTheEdgeActorIds().contains(actorId) || this.upkeep.atTheEdgeByFood(actorId);
        this.traders.hungry(hungry);
        this.neighbourTrades.hungry(hungry, village -> this.dutyCapture.residents().stream()
            .anyMatch(view -> view.villageKey().equals(village) && hungry.test(view.actorId())));
        tradersLater.set(this.traders);
        try {
            this.traders.roadReadings(ai.epic.villagers.population.VillagerParkedInventories.load(
                plugin.getDataFolder().toPath().resolve("trader-road-inventories.yml")));
        } catch (java.io.IOException failure) {
            plugin.getLogger().warning("Travelling traders' road readings could not be read (" + failure.getMessage()
                + "); only new departure readings will be available as a fallback to Core.");
        }
        // A trader on the road has no body by design; a restart mid-journey must not have it "put back" as lost.
        this.parking.bodilessInventories(actorId -> this.traders.onTheRoadWith(actorId));
        try {
            this.relocations = new VillagerRelocations(database, api.actors(), api.navigation(), this.engagements, roster,
                this.traders::activeActorIds, this.traders::roadTarget, plugin.getLogger());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("EpicAI Villagers could not read its residents' journeys: " + failure.getMessage(), failure);
        }
        this.parking.relocating(this.relocations::relocating);
        this.parking.replacementDebts(replacements::debtAt);
        final ai.epic.villagers.population.VillagerPlayerBedClaims playersBeds = ai.epic.villagers.population.VillagerPlayerBedClaims.paper();
        this.parking.claimedBeds((world, bed) -> playersBeds.claimed(world, bed.bedX(), bed.bedY(), bed.bedZ()));
        this.parking.bodilessPlaces((identity, actor) -> this.relocations.onTheRoadAt(identity, actor)
            .or(() -> this.traders.onTheRoadAt(actor)));
        replacements.guestSlots(this.relocations::guestSlot);
        this.relocations.onLost(resident -> replacements.putBack(resident, "the road to its new village"));
        final java.util.function.Predicate<ai.epic.villagers.population.VillagerTraderTripStore.Row> onItsRoad =
            row -> row.phase().equals("OUTBOUND") || row.phase().equals("RETURNING");
        replacements.sparingBodiless(actorId -> this.traders.travelling(actorId) || this.relocations.onTheRoad(actorId) || trips.trips().stream()
            .anyMatch(row -> row.actorId().equals(actorId.value()) && onItsRoad.test(row)));
        this.neighbourTrades.visitors(this.traders::visitors, VillagerTravellingTraders.REASON);
        this.crafting.visitorProduction(new VillagerVisitorCrafts(api.inventory(),this.wishlists::wishes,
            this.traders::visitorsOf,this.traders::shopping,this.neighbourTrades::production,this.neighbourTrades::spareItems));
        this.activityReporter.travelling(actorId -> this.traders.travelling(actorId) || this.relocations.travelling(actorId)
            ? api.actors().snapshot(actorId).value() : java.util.Optional.empty());
        this.holds = this.holdPreemption();
        this.farms.deferDeposits(this.hillErrands::defersDeposit);
        this.traders.holdTrips(village -> this.errandHolds.villages(VillagerErrandHolds.TRADE).contains(village));
        // Every resident keeps its bed, whatever Core lists. A trader Core knows no more for ten awake minutes, and anyone else
        // Core has lost, is put back at its bed as the same character, as a body Core lost at a start is (same identity):
        // nothing in the world killed it.
        this.traders.lostTraders(actorId -> api.actors().snapshot(actorId).value().isPresent(),
            actorId -> replacements.recordBodyMissing(actorId, "the road it was lost on"));
        this.lostResidents = new ai.epic.villagers.population.VillagerLostResidents(api.actors(), roster,
            resident -> this.parking.bringsBack(resident.identityId()) || replacements.debtAt(resident.bedSlotKey()).isPresent()
                || population.provisioning(resident.owner()) || this.relocations.relocating(resident.identityId())
                || trips.trips().stream().anyMatch(row -> row.identityId().equals(resident.identityId()) && onItsRoad.test(row))
                || roster.visitingSeller(resident),
            resident -> replacements.putBack(resident, "its lists any more"));
        this.reliefFacts = new VillagerReliefFacts(() -> union(this.upkeep.atTheEdgeActorIds(), this.upkeep.starvingActorIds()),
            api.inventory(), this.chestReads, this.farms::fieldCounts, this.forests::rootCandidates, this.forests::treesSurveyed);
        // Sales from a village's store (API 3.4): what its chests spare above its keep, fetched by the selling resident.
        final VillagerStoreStock storeStock = new VillagerStoreStock(this.catalog, VillagerStorehouse.paper(), this.chestReads,
            this.reliefFacts::of, this.storehouse::forSale);
        this.storeStock=storeStock;
        final VillagerStoreErrands storeErrands = new VillagerStoreErrands(api.inventory(), this.workOutcomes, storeStock, this.activity);
        this.requests.store(storeStock, storeErrands);
        storeErrands.obligations(this.obligations);
        // Orders to crafters (API 3.5): made from the player's materials, the crafter's and the store's, at the village's table.
        final VillagerWorkstationBlocks orderTables = new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper());
        final java.util.function.Function<VillagerResidentView, java.util.Optional<ai.epic.core.api.WorldPosition>> orderTable = view ->
            orderTables.table(view.world(), this.catalog.features(view.villageKey(), ai.epic.villagers.api.VillagerVillageFeatureKind.WORKSTATION)
                    .stream().filter(station -> station.worldId().equals(view.world().getUID())).toList())
                .filter(cell -> Math.abs(cell.y() - view.villageCenter().getBlockY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
                .map(cell -> ai.epic.villagers.core.VillagerWorldPositions.blockCenter(view.world(), cell.x(), cell.y(), cell.z()));
        final VillagerCraftOrders craftOrders = new VillagerCraftOrders(storeStock,
            actorId -> api.inventory().snapshot(actorId).value().map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts)
                .orElse(java.util.Map.of()),
            orderTable, (crafter,captured,tick)->this.craftDispatch.blocked(crafter.actorId()) ? java.util.Optional.of("craft_unresolved")
                : this.crafting.villageFirst(crafter,captured,tick), new VillagerTradeAppraiser(values::now));
        craftOrders.waiting(this.crafting::waitingOrder);
        // Planting for players (API 3.7): on the block the player shows, kept clear of what gardens keep clear of.
        final VillagerPlantErrands plantErrands = new VillagerPlantErrands(api.inventory(), api.worldActions(), this.workOutcomes, storeErrands,
            java.time.Instant::now);
        plantErrands.obligations(this.obligations, this.activity);
        // Each place is read again just before the planting or placing, in loaded chunks (Minds, as director, 2026-11-15).
        plantErrands.blocks(VillagerQuarrySites.paper());
        this.requests.plants(plantErrands, this.keepClear::ofGardens);
        // Placing for players (API 3.9): their own blocks, where they looked, kept clear of what gardens keep clear of.
        final VillagerPlaceErrands placeErrands = new VillagerPlaceErrands(api.inventory(), api.worldActions(), this.workOutcomes,
            java.time.Instant::now);
        placeErrands.obligations(this.obligations);
        placeErrands.blocks(VillagerQuarrySites.paper());
        this.requests.placings(placeErrands, this.keepClear::ofGardens);
        // No cave web is cut on a column the village keeps clear.
        this.caveCobwebs.keptClear(this.keepClear::ofGardens);
        this.caveCobwebs.thundering(org.bukkit.World::isThundering);
        this.caveCobwebs.atTheEdge(actorId -> this.upkeep.atTheEdgeActorIds().contains(actorId) || this.upkeep.atTheEdgeByFood(actorId));
        final VillagerCraftErrands craftErrands = new VillagerCraftErrands(api.inventory(),this.craftDispatch, this.workOutcomes, storeErrands, craftOrders,
            orderTable, this.activity);
        craftErrands.obligations(this.obligations);
        this.requests.crafts(craftOrders, craftErrands);
        // Relief by trader ("Let traders reach it"): what each village holds and lacks, and each trader's nature.
        this.traders.relief(new VillagerTravellingTraders.Relief() {
            @Override
            public VillagerReliefRule.Village village(final String key, final VillagerResidentCapture capture) {
                return VillagerRuntimeHost.this.reliefFacts.of(key, capture);
            }

            @Override
            public double generosity(final java.util.UUID identityId) {
                return dispositions.of(identityId).value(ai.epic.villagers.api.VillagerDisposition.GENEROSITY);
            }
        });
        this.pitExit.releaseFromAHole(actorId -> this.holds.preempt(Set.of(actorId), Bukkit.getCurrentTick()));
        this.pitExit.leafLeftFor(actorId -> this.leafEscape.leftForAPlayer().contains(actorId));
        // Sandstone, terracotta and cobblestone are dug only where they cannot be anyone's building.
        this.pitExit.wildWalls(new VillagerWildWalls(this.construction.villagePlans()::piecesNear, VillagerQuarrySites.paper()));
        // A village's own barricades and plot frames are never a way out, for the hole's walk or the perch's stair.
        final VillagerOwnBlocks own = VillagerOwnBlocks.registered(this.doorBarricade.ledger(), this.farmBuilding,
            (world, village) -> java.util.Optional.ofNullable(this.capture.villages().get(village))
                .map(found -> found.world().getUID().equals(world)).orElse(false));
        this.pitExit.ownBlocks(own);
        this.perchExit.ownBlocks(own);
        this.perchExit.remember(new VillagerPerchedStore(database, activity), roster);
        this.perchExit.releaseFromAPerch(actorId -> this.holds.preempt(Set.of(actorId), Bukkit.getCurrentTick()));
        // A door is opened before any other walk of the one who opens it: every owner's work with it ends.
        this.doorBarricade.releaseBeforeOpening(actorId -> this.holds.preempt(Set.of(actorId), Bukkit.getCurrentTick()));
        this.views = new VillagerPublicViews(this.activityReporter, this.policyActivities, this.wishlists, this.requests, new VillagerVillageSnapshots(
            () -> this.capture, this.catalog, this.gatherBuildings::building, this.alert::alarmedVillages, VillagerVillageSnapshots.paper(),
            villageNames),
            this.holds, this.encounters, this.speech, new VillagerVillageDescriptions(() -> this.capture, this.catalog,
                new VillagerVillageDescriptions.Sources(
                    village -> village.world().getBiome(
                        village.center().getBlockX(), village.center().getBlockY(), village.center().getBlockZ()).getKey().toString(),
                    org.bukkit.World::getSeaLevel,
                    (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4)
                        ? java.util.Optional.of(world.getBlockAt(x, y, z).getType().getKey().toString()) : java.util.Optional.empty(),
                    village -> this.construction.villagePlans().status(village).map(VillagerVillagePlans.Status::houses),
                    village -> this.construction.villagePlans().plan(village).map(plan -> plan.pieces().size()),
                    village -> this.gatherBuildings.building(village).isPresent(),
                    this.farms::fieldCells,
                    village -> this.quarry.quarries().containsKey(village),
                    village -> this.construction.walls().plan(village).map(plan -> plan.columns().size()),
                    villageNames)), this.personalStorage.observations());
        this.log = new VillagerRuntimeLog(plugin.getLogger(), this.activity);
        this.featureSurveys = new VillagerFeatureSurveys(
            new VillagerVillageFeatureSurvey(), this.catalog, this.farms, this.forests, this.herds, this.log,
            Bukkit::getCurrentTick, () -> !this.serverStopping && this.parking.active() && !this.rest.resting(),
            this.afterTick
        );
        this.kills = new VillagerResidentKills(() -> this.capture, directory, this.activity);
        this.episodes.onFlight(this.talkEndings::threatFlight);
        this.events = new VillagerCoreEventRouter(api.events(), plugin.getLogger())
            .on(CoreEventKind.NAVIGATION, "navigation_outcomes", this.outcomes::onEvent)
            .on(CoreEventKind.WORLD_ACTION, "world_action_outcomes", this.workOutcomes::onEvent)
            .on(CoreEventKind.INVENTORY, "inventory_outcomes", this.workOutcomes::onEvent)
            .on(CoreEventKind.CONTROL, "entity_interaction_outcomes", this.workOutcomes::onEvent)
            .on(CoreEventKind.EXCHANGE, "exchange_outcomes", this.workOutcomes::onEvent)
            .on(CoreEventKind.STATE, "reflex_episodes", this.episodes::onEvent)
            .on(CoreEventKind.NAVIGATION, "perch_failed_walks", this.perchExit::onEvent)
            .on(CoreEventKind.NAVIGATION, "trapped_failed_walks", this.trapped::onEvent)
            .on(CoreEventKind.NAVIGATION, "depression_failed_approach", this.pitExit::onEvent)
            .on(CoreEventKind.CONTROL, "bed_entries", beds::onEvent)
            .on(CoreEventKind.CONTROL, "resident_kills", this.kills::onEvent)
            .on(CoreEventKind.CONTROL, "resident_kill_loot", event -> killLoot.onKill(event, this.capture))
            .on(CoreEventKind.INTERACTION, "player_greetings", this.greetings::onEvent)
            .on(CoreEventKind.INTERACTION,"actual_player_contacts",this.recognition::onEvent)
            .on(CoreEventKind.EXCHANGE,"actual_trade_contacts",this.recognition::onEvent)
            .on(CoreEventKind.ACTOR_LIFECYCLE, "resident_deaths", replacements::onLifecycleEvent)
            .on(CoreEventKind.ACTOR_LIFECYCLE, "death_places", new VillagerHostileDeaths(() -> this.capture, directory, this.errandHolds,
                this.deathPlaces, Bukkit::getWorld, Bukkit::getCurrentTick, this.guards::reportDeath)::onDeath);
        final VillagerOperatorLevers.Host seen = new VillagerOperatorLevers.Host() {
            @Override public VillagerResidentCapture capture() { return VillagerRuntimeHost.this.capture; }
            @Override public VillagerResidentCapture dutyCapture() { return VillagerRuntimeHost.this.dutyCapture; }
            @Override public Map<ActorId, String> busyForEncounters() { return VillagerRuntimeHost.this.busyForEncounters(); }
            @Override public Set<ActorId> busyForTrades() {
                return VillagerRuntimeHost.this.busyForTrades(VillagerRuntimeHost.this.engagements.activeActorIds(), VillagerRuntimeHost.this.tradeWork());
            }
            @Override public Set<ActorId> working() { return VillagerRuntimeHost.this.working(); }
            @Override public Map<String, Set<ActorId>> lastHolders() { return VillagerRuntimeHost.this.lastHolders; }
            @Override public long lastPassBegan() { return VillagerRuntimeHost.this.lastPassBegan; }
            @Override public long lastPassEnded() { return VillagerRuntimeHost.this.lastPassEnded; }
            @Override public long lastPassIdle() { return VillagerRuntimeHost.this.lastPassIdle; }
            @Override public long passesFailed() { return VillagerRuntimeHost.this.passesFailed; }
        };
        final VillagerPlanReport plan = new VillagerPlanReport(seen, this.construction, this.dirtPit, this.farmBuilding, this.forests,
            this.wishlists, this.activity, this.guards, this.roam, this.rhythm, new VillagerFoodReport(this.upkeep, this.farms, this.farmBuilding,
                this.chestReads::stock, actorId -> api.inventory().snapshot(actorId).value()
                    .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts)), Bukkit::getCurrentTick);
        this.levers = new VillagerOperatorLevers(seen, this.traders, this.episodes, this.guards, this.reconciler, this.encounters, this.alert,
            this.neighbourTrades, this.doorBarricade, this.guardPosts, this.rally, api, plan);
        this.reads = new VillagerOwnerReads(seen, plan, this.alert, this.activityReporter, this.policyActivities, this.wishlists, this.obligationReads, this.upkeep,
            new VillagerResidentWaits(new VillagerResidentWaits.Sources() {
                @Override public VillagerResidentParking.State parking() { return VillagerRuntimeHost.this.parking.state(); }
                @Override public boolean relocating(final java.util.UUID identityId) {
                    return VillagerRuntimeHost.this.relocations.relocating(identityId);
                }
                @Override public java.util.Optional<ai.epic.villagers.population.VillagerMissingResident> missing(final java.util.UUID identityId) {
                    return VillagerRuntimeHost.this.parking.missing().stream()
                        .filter(missing -> missing.resident().identityId().equals(identityId)).findFirst();
                }
                @Override public Set<ActorId> shelteringUnarmed() { return VillagerRuntimeHost.this.reconciler.shelteringUnarmed(); }
                @Override public int[] chests(final String villageKey) { return VillagerRuntimeHost.this.chestReads.standing(villageKey); }
            }, this.rest, this.alert, this.engagements, this.trapped, this.upkeep, this.cutOff, this.wake, Bukkit::getCurrentTick),
            this.rest::resting, this.relocations::relocating, Bukkit::getCurrentTick);
        this.fishing.phaseSurveys(
            this.afterTick,
            Bukkit::getCurrentTick, view -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                && Bukkit.getWorld(view.world().getUID()) == view.world()
                && !this.alert.alarmedVillages().contains(view.villageKey())
                && this.engagements.activeFor(view.actorId()).isEmpty()
                && roster.byOwner(view.resident().owner()).filter(resident -> resident.identityId().equals(view.resident().identityId())).isPresent()
                && this.api.actors().snapshot(view.actorId()).value()
                    .filter(actor -> actor.bindingAvailable() && actor.providerKey().equals(view.snapshot().providerKey()))
                    .flatMap(actor -> actor.position()).filter(pos -> pos.worldId().equals(view.world().getUID())
                        && Math.abs(pos.y() - view.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB).isPresent());
    }

    /** @return the operator's levers and reports, for the command handler */
    public VillagerOperatorLevers levers() {
        return this.levers;
    }

    /** @return what the behaviours know of villages and residents, for the AI tools to look at */
    public VillagerRuntimeReads reads() {
        return this.reads;
    }

    /** Ends a hill farmer's patrol, stroll and walk home before it stores its harvest; the walk home is asked again after. */
    private void releaseForHarvest(final ActorId actorId) {
        this.guards.preempt(actorId, Bukkit.getCurrentTick());
        this.endStroll(actorId, Bukkit.getCurrentTick());
        this.rhythm.preempt(actorId);
    }

    /** Ends a resident's village stroll, and its leisure outing, because an owner has work for it. */
    private boolean endStroll(final ActorId actorId, final long currentTick) {
        final boolean outing = this.leisure != null && this.leisure.preempt(actorId, currentTick);
        return this.roam.preempt(actorId, currentTick) || outing;
    }

    /** @return the seed gathering, null until the constructor has made it; read by the wishlists made before it */
    private VillagerPlantGathering seedGrass() {
        return this.seeds;
    }

    /** Rewrites every resident's label on the next passes, after a player changed whether they see them. */
    public void refreshLabels() {
        this.labels.refresh();
    }

    /** @param sink hears each village alarm rise and end and each surveyed feature found or gone (village events) */
    public void onVillageEvents(final VillagerVillageEventSink sink) {
        this.alert.onAlarmChange(sink::alarm);
        this.featureSurveys.onChange(VillagerVillageSnapshots.paper(), sink);
        this.traders.onVisits((visit, arrived) -> sink.visitor(visit.hostVillage(), visit, arrived));
        this.kills.onKills(sink::kill);
    }
    /** Composition-owned durable resident-journal recovery; never issues actor behavior or model calls. */
    /**
     * Installs the sweep that removes the residents of villages an operator had forgotten, run before each
     * reconciliation, and tells the reconciler which beds those are ({@code VillagerForgottenVillages}).
     */
    public void forgottenVillages(final Runnable sweep, final java.util.function.Predicate<ai.epic.villagers.subject.VillageBedOwnerKey> forgotten) {
        this.forgottenSweep = java.util.Objects.requireNonNull(sweep, "sweep");
        this.reconciler.ignoring(forgotten);
        this.relocations.forgotten(forgotten);
    }

    /** @return the owner that sends a forgotten village's residents to another village */
    public VillagerRelocations relocations() {
        return this.relocations;
    }

    /** Installs the pass that gives a resident whose bed is gone a free bed, run before population fill ({@code VillagerLostBeds}). */
    public void lostBeds(final Runnable pass) {
        this.lostBeds = java.util.Objects.requireNonNull(pass, "pass");
    }

    public void residentEventMaintenance(final Runnable maintenance) { this.residentEventMaintenance=java.util.Objects.requireNonNull(maintenance); }

    /**
     * @param relations each character's friends and pastimes a consumer stored (Villagers API 3.3), read in free time;
     *     {@code VillagerRelations.NONE} for every character keeps residents as they were
     */
    public void relations(final java.util.function.Function<java.util.UUID, ai.epic.villagers.api.VillagerRelations> relations) {
        this.leisure.relations(relations);
        this.greetings.relations(relations);
        // Whom each likes and dislikes (API 3.8) changes favours, gifts, deals, encounters and prices, by Villagers' rules.
        final VillagerStandings standings = new VillagerStandings(relations);
        this.requests.standings(standings);
        // The log trade with players ("Villages and players"): a village with no forester buys its log needs.
        this.requests.villageNeeds(view -> VillagerForestWorkCoordinator.villageLogNeeds(view, this.dutyCapture,
            actorId -> this.wishlists.wishes(actorId).value().orElse(List.of())));
        this.gifts.standings(standings);
        this.encounters.standings(standings);
        this.neighbourTrades.standings(standings);
    }

    /** @param sink hears each resident's hunger change: starving, at the edge, fed (Villagers API 3.1) */
    public void onResidentHunger(final VillagerMealBreaks.HungerSink sink) {
        this.upkeep.onHunger(sink);
    }

    /** @param sink hears each encounter between residents start, be extended and end (Villagers API 2.9) */
    public void onEncounterEvents(final VillagerResidentEncounters.Sink sink) {
        this.encounters.onEvents(sink);
    }

    /**
     * Retires the departing character's debt and physical perch state before its bed actor is reused.
     * @param person original character from the roster's death, removal or replacement event
     */
    public void characterDeparted(final ai.epic.villagers.api.VillagerResidentProfile person) {
        this.perchExit.departed(person.actorId(), person.identityId(), person.bedSlotKey());
        this.obligations.forget(person.identityId());
    }

    /** @return the travelling traders, for the public village service's visit reads (Villagers API 2.15) */
    public VillagerTravellingTraders traders() {
        return this.traders;
    }

    /** @return what the public services read: activity, wishlists, resident requests and village snapshots */
    public VillagerPublicViews views() {
        return this.views;
    }

    /** @return each village's recorded plan */
    public VillagerVillagePlans villagePlans() {
        return this.construction.villagePlans();
    }

    /** @return the villages' wall plans */
    public VillagerWallPlans walls() {
        return this.construction.walls();
    }

    /**
     * Subscribes to Core's events and starts the coordinators and the repeating end-of-tick
     * duty pass.
     *
     * @throws IllegalStateException when Core refuses the event subscription
     */
    public void start() {
        if (this.task != null) {
            throw new IllegalStateException("Villagers runtime host is already started.");
        }
        final ApiResult<EventSubscription> subscribed = this.events.open();
        if (!subscribed.succeeded()) {
            throw new IllegalStateException(
                "EpicAI-Core refused the Villagers event subscription: " + subscribed.code()
                    + " " + subscribed.message()
            );
        }
        try {
            this.dirtPit.phaseSurfaces(new VillagerPitSurfaceSurveys(this.pitGround,
                this.afterTick,
                Bukkit::getCurrentTick, world -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && Bukkit.getWorld(world.getUID()) == world));
            this.gleaning.phaseSurveys(
                this.afterTick,
                Bukkit::getCurrentTick, view -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && Bukkit.getWorld(view.world().getUID()) == view.world()
                    && !this.alert.alarmedVillages().contains(view.villageKey())
                    && this.engagements.activeFor(view.actorId()).isEmpty()
                    && this.api.actors().snapshot(view.actorId()).value()
                        .filter(actor -> actor.providerKey().equals(view.snapshot().providerKey()))
                        .flatMap(actor -> actor.position()).filter(pos -> pos.worldId().equals(view.world().getUID())).isPresent());
            this.forests.phaseSurveys(
                this.afterTick,
                Bukkit::getCurrentTick, world -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && Bukkit.getWorld(world.getUID()) == world);
            this.construction.groundPreparations().scheduleWith(
                this.afterTick,
                Bukkit::getCurrentTick, village -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && !this.alert.alarmedVillages().contains(village.key())
                    && Bukkit.getWorld(village.world().getUID()) == village.world());
            this.homeLights.phaseSurveys(
                this.afterTick,
                Bukkit::getCurrentTick, world -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && Bukkit.getWorld(world.getUID()) == world);
            this.maintenance = new VillagerDutyMaintenance(
                this.afterTick,
                Bukkit::getCurrentTick, original -> !this.serverStopping && this.parking.active() && !this.rest.resting()
                    && original == this.capture && original.villages().values().stream()
                        .allMatch(village -> Bukkit.getWorld(village.world().getUID()) == village.world())
                    && this.currentMaintenanceRoster.test(original));
            this.doorBarricade.phaseMaintenance(this.maintenance, key -> !this.alert.alarmedVillages().contains(key));
            this.recognition.start();
            this.population.start();
            this.task = this.afterTick.every(STARTUP_DELAY_TICKS, PERIOD_TICKS, this::tick);
            this.plugin.getServer().getPluginManager().registerEvents(this.tickEnd, this.plugin);
        } catch (RuntimeException failure) {
            this.population.stop();
            this.events.close();
            this.replacements.stop();
            throw failure;
        }
    }

    /** Current emergency refusal or regular preemption code when a new conversation requests this resident. */
    public java.util.Optional<String> pendingForTalk(ActorId actor) {
        if (this.episodes.has(actor, ai.epic.core.api.actor.ReflexEpisodeKind.THREAT_FLIGHT)) {
            return java.util.Optional.of(VillagerTalkEndings.THREAT_FLIGHT);
        }
        if (this.dutyCapture.byActor(actor).filter(view -> this.alert.alarmedVillages().contains(view.villageKey())).isPresent()) {
            return java.util.Optional.of(VillagerTalkEndings.VILLAGE_ALARMED);
        }
        return this.views().holds().pendingFor(actor);
    }

    /** Connects initialized private journals to Core's confirmed native player-window settlements.
     * @param gifts writer for delivered gifts
     * @param ground writer for physically accepted free ground gifts
     * @param sales writer for paid merchant result takes */
    public void installWindowJournals(
            Optional<WindowDelivery<ai.epic.villagers.api.VillagerGiftReceipt>> gifts,
            Optional<WindowDelivery<ai.epic.villagers.api.VillagerAcceptedGiftReceipt>> ground,
            Optional<WindowDelivery<ai.epic.villagers.api.VillagerMerchantReceipt>> sales) {
        this.requests.installPlayerWindows(this.api, () -> !this.serverStopping && this.parking.active(), gifts, sales);
        if (this.requests.groundApprovals() != null) ground.ifPresent(this.requests.groundApprovals()::giftHistory);
        this.requests.installStoreWindows(this.api, () -> !this.serverStopping && this.parking.active(), this.stateDatabase, this.storehouse);
    }

    /** Private settlement sink wired once by the plugin before the first server tick. */
    @FunctionalInterface
    public interface WindowDelivery<R> {
        /** Persists this original positive delivery idempotently.
         * @param receipt original confirmed physical transfer
         * @throws java.io.IOException if publication needs retry */
        void append(R receipt) throws java.io.IOException;
    }

    /** Cancels the task and active requests, then logs any vehicle withdrawal that Core left unconfirmed. */
    public void stop() {
        // A park suspends behaviours too; only here is no later pass to come (VillagerRequestRunner#stopAll).
        this.serverStopping = true;
        this.policyActivities.invalidate();
        // A village alarmed now starts alarmed at the next start (Minds, as director, 2026-11-15: Lina).
        this.keepAlarms();
        if (this.task != null) {
            this.task.run();
            this.task = null;
        }
        org.bukkit.event.HandlerList.unregisterAll(this.tickEnd);
        this.afterTick.clear();
        this.events.close();
        org.bukkit.event.HandlerList.unregisterAll(this.herds);
        this.suspendBehaviors();
        this.personalStorage.close();
        this.cropDropTrace.close();
        org.bukkit.event.HandlerList.unregisterAll(this.gleaning);
        this.requests.closeApprovals();
        this.boatTravel.unconfirmedWithdrawals().ifPresent(this.plugin.getLogger()::warning);
        this.featureSurveys.clear();
        this.parking.stop();
        this.population.stop();
        this.replacements.stop();
    }

    /**
     * Ends every behavior and its Core requests while keeping the event subscription and the
     * task, for a park ({@link VillagerResidentParking}); behaviors start afresh once residents
     * are back.
     */
    public void suspendBehaviors() {
        if (this.maintenance != null) this.maintenance.suspend();
        this.dirtPit.suspendSurfaces();
        this.gleaning.suspendSurveys();
        this.fishing.suspendSurveys();
        this.homeLights.suspendSurveys();
        this.forests.suspendSurveys();
        this.featureSurveys.suspend();
        this.farPlants.clear();
        this.policyActivities.invalidate();
        this.boatTravel.stop();
        this.naturalSpawning.stop();
        this.facing.stop();
        this.guardResponse.stop();
        this.watch.stop();
        this.alert.stop();
        this.raids.stop();
        this.rally.stop();
        this.guardPosts.stop();
        this.ladderPrep.stop();
        this.doorways.stop();
        this.wishlists.stop();
        this.gleaning.stop();
        this.berries.stop();
        this.seeds.stop();
        this.savedTrees.stop();
        this.construction.stop();
        this.farmBuilding.stop();
        this.storehouse.stop();
        this.gifts.stop();
        this.crafting.stop();
        this.guestBedCrafting.stop();
        this.guestBeds.stop();
        this.personalStorage.suspend();
        this.smelting.stop();
        this.quarry.stop();
        this.mountain.stop();
        this.dirtPit.stop();
        this.pitGround.stop();
        this.houseGaps.stop();
        this.lavaCover.stop();
        this.logStripping.stop();
        this.pitExit.stop();
        this.harmfulGround.stop();
        this.leafEscape.stop();
        this.perchExit.stop();
        this.trapped.stop();
        this.hillErrands.stop();
        this.hillHarvest.stop();
        this.bedside.stop();
        this.hoeWishes.stop();
        this.edgeStandIns.stop();
        this.famineHunt.stop();
        this.stringHunt.stop();
        this.gardens.stop();
        this.chestReads.stop();
        this.gardenTilling.stop();
        this.stock.stop();
        this.gatherBuildings.stop();
        this.calls.stop();
        final var unclearedSpeech=this.speech.stop();
        if(!unclearedSpeech.isEmpty()){this.activity.warning("Consumer speech label cleanup remains unconfirmed for "+unclearedSpeech.size()
            +" actor(s): "+unclearedSpeech.stream().limit(8).toList()+"; no cleared-state claim.");}
        this.guardAreas.stop();
        this.homes.stop();
        this.upkeep.stop();
        this.callHome.stop();
        this.leisure.stop();
        this.gear.stop();
        this.shelter.stop();
        this.farms.stop();
        this.forests.stop();
        this.growth.stop();
        this.fishing.stop();
        this.deadBushes.stop();
        this.cobwebs.stop();
        this.flowers.stop();
        this.vines.stop();
        this.hay.stop();
        this.caveCobwebs.stop();
        this.caveCensus.clear();
        this.herds.stop();
        this.mounts.stop();
        this.saddling.stop();
        this.guards.stop();
        this.roam.stop();
        this.rhythm.stop();
        this.requests.stopAll(Bukkit.getCurrentTick(), this.serverStopping);
        this.neighbourTrades.stop(Bukkit.getCurrentTick());
        // A server stop and a park alike keep the trips, taken up at the next start or once the residents are back.
        this.traders.stop();
        this.encounters.stop(Bukkit.getCurrentTick());
        this.engagements.clear();
        this.outcomes.clear();
        this.workOutcomes.clear();
        this.episodes.clear();
        this.greetings.clear();
        this.goalWaits.clear();
    }

    private void tick() {
        this.featureSurveys.suspend();
        this.savedTrees.suspend();
        this.farPlants.suspend();
        this.caveCensus.suspend();
        this.policyActivities.invalidate();
        try {
            final long currentTick = Bukkit.getCurrentTick();
            this.craftDispatch.recover();
            this.carriedNavigation.recover();
            this.residentEventMaintenance.run();
            this.requests.pollPlayerWindows();
            this.lastPassBegan = currentTick;
            VillagerResidentReconciler.ReconciliationSummary reconciliation = null;
            if (currentTick >= this.nextReconciliationTick) {
                // Before the capture is built, so a forgotten village's residents are in no pass's capture.
                this.forgottenSweep.run();
                final VillagerResidentReconciler.Result result =
                    this.reconciler.reconcile(currentTick);
                this.capture = result.capture();
                this.relocations.seen(this.capture);
                reconciliation = result.summary();
                this.nextReconciliationTick = currentTick + RECONCILIATION_PERIOD_TICKS;
                this.log.reconciliation(reconciliation);
            }
            final VillagerResidentCapture capture = this.alert.overlay(this.capture, this.gatherBuildings::has);
            this.dutyCapture = capture;
            if (!this.parking.active()) {
                this.maintenance.suspend();
                this.dirtPit.suspendSurfaces();
                this.gleaning.suspendSurveys();
                this.fishing.suspendSurveys();
                this.homeLights.suspendSurveys();
                this.construction.groundPreparations().clear();
                this.forests.suspendSurveys();
                this.farPlants.clear();
                this.caveCensus.pause();
                this.boatTravel.stop();
                this.naturalSpawning.stop();
                this.lastPassIdle = currentTick;
                this.idleSince = this.idleSince == Long.MIN_VALUE ? currentTick : this.idleSince;
                this.fieldDays.idle();
                this.parking.tick();
                return;
            }
            final boolean resting = this.rest.restsThisPass(currentTick, Bukkit.getOnlinePlayers().size());
            this.boatTravel.tick(capture,resting);
            this.naturalSpawning.tick(currentTick, false, resting, this.capture.complete(), this::naturalSpawnAreas);
            if (this.reconciler.pauseHunger(resting)) {
                this.nextReconciliationTick = currentTick + 1L;
            }
            if (this.rest.began()) {
                this.wake.stop();
                // A guard's patrol is a cyclic walk that never ends by itself (Minds, 2026-11-13, as director: guards walked
                // laps all night at rest toward posts whose chunks had unloaded); the coordinator gives each guard on shift
                // its patrol again at the wake.
                final int patrols = this.guards.activeActorIds().size();
                this.guards.stop();
                // Every other walk under way ends too ("End all walks at rest"); its owner gives it again
                // when a player joins.
                final var walks = new VillagerRestWalkEnd(this.api.actors()::activity, this.api.navigation(), VillagerCallHome::inWater,
                    () -> union(this.traders.activeActorIds(), this.boatTravel.carryingActorIds()),
                    (held, tick) -> this.holds.preempt(held, tick)).end(capture, currentTick);
                if (patrols > 0 || walks.walking() > 0 || walks.unread() > 0) {
                    this.plugin.getLogger().info("The villages rest: " + patrols + " guard patrol(s) and " + walks.walking()
                        + " other walk(s) ended (" + walks.cancelled() + " cancelled in Core with no owner), "
                        + walks.unread() + " resident(s) unread; each is given its work again when a player joins.");
                }
            }
            this.growth.tick(currentTick, this.capture, resting);
            if (resting) {
                this.maintenance.suspend();
                this.dirtPit.suspendSurfaces();
                this.gleaning.suspendSurveys();
                this.fishing.suspendSurveys();
                this.homeLights.suspendSurveys();
                this.construction.groundPreparations().clear();
                this.forests.suspendSurveys();
                this.farPlants.clear();
                this.caveCensus.pause();
                this.lastPassIdle = currentTick;
                this.idleSince = this.idleSince == Long.MIN_VALUE ? currentTick : this.idleSince;
                this.fieldDays.idle();
                if (this.replacements.pendingCount() > 0 && currentTick >= this.nextReplacementTick) {
                    this.deathPlaces.tick(currentTick, java.util.List.of(), Bukkit::getWorld);
                    this.replacements.tickAtRest();
                    this.nextReplacementTick = currentTick + REPLACEMENT_PERIOD_TICKS;
                } else if (this.replacements.preparingReplacement()) {
                    this.replacements.tick();
                }
                // At rest no work begins, but nobody is left in the water: a swimmer is walked on until it stands on dry ground.
                this.callHome.seeSwimmersThrough(currentTick, capture, VillagerCallHome::inWater);
                return;
            }
            this.perchExit.beforeWork(this.capture);
            if (this.rest.woke()) {
                // Sixty residents asking their walks in one second saturate Core's planners (Core, 2026-11-13): food work first.
                this.wake.wake(currentTick, capture.residents(), view -> ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isFarmerRole(view.professionId())
                    || this.wishlists.wishes(view.actorId()).value().orElse(java.util.List.of()).stream()
                        .anyMatch(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED
                            && wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD));
            }
            final Set<ActorId> waking = this.wake.waiting(currentTick);
            // One trapped where it stands is asked no walk until its wait is over (Minds, 2026-11-14, with core-scout).
            this.trapped.tick(currentTick, this.capture);
            final Set<ActorId> trappedHeld = this.trapped.heldActorIds(currentTick);
            // One trapped with no way off, not crawling, is still free for the hole, leaf and perch exits, which read the world.
            final Set<ActorId> trappedHeldFromExits = this.trapped.heldFromExitsActorIds(currentTick);
            if (this.idleSince != Long.MIN_VALUE) {
                // A rest or park is no lack of progress: no crafter's order is dropped for the time nobody worked.
                this.lastCraftIdleCredit = currentTick - this.idleSince;
                this.crafting.idled(this.lastCraftIdleCredit);
                this.idleSince = Long.MIN_VALUE;
                this.crafting.beforeOrders();
            }
            if (!waking.isEmpty()) {
                this.ordersAfterWake = currentTick + VillagerCrafting.CHECK_PERIOD_TICKS;
            }
            if (currentTick <= this.ordersAfterWake) {
                // Keep wants behind the latest wake turn without replaying the initial all-village crafting look.
                this.crafting.holdWantsThrough(this.ordersAfterWake);
            }
            this.fieldDays.tick(this.capture);
            this.featureSurveys.tick(currentTick, this.capture);
            this.gatherBuildings.tick(currentTick, this.capture);
            this.ladderPrep.observeRungs(currentTick, this.capture);
            this.guestBeds.observe(this.capture);
            this.personalStorage.observe(this.capture);
            this.guestBedCrafting.observe(this.capture,currentTick);
            this.wishlists.tick(currentTick, this.capture);
            this.savedTrees.admit(currentTick, this.capture, Bukkit::getCurrentTick,
                () -> !this.serverStopping && this.parking.active() && !this.rest.resting(),
                this.afterTick);
            final VillagerResidentCapture planCapture = this.capture;
            this.maintenance.begin(currentTick, planCapture);
            this.maintenance.plan(currentTick, now -> this.construction.plan(now, planCapture));
            this.labels.forget(this.speech.tick(currentTick));
            this.labels.tick(capture, this.speech.speaking());
            final int guardAreasSet = this.guardAreas.tick(capture, this.guardPosts::post);
            final int homesClaimed = this.homes.tick(currentTick, capture);
            this.engagements.expire(currentTick);
            // A consumer's talk ends with notice for an alarm, the resident's night, or a starving neighbour no free resident feeds.
            this.talkEndings.tick(currentTick, capture, this.alert.alarmedVillages(), this.upkeep.atTheEdgeActorIds(),
                union(this.lastGiftsBusy, union(this.engagements.activeActorIds(), this.requests.activeActorIds())));
            this.requests.tick(currentTick, this.reconciler.interactions(capture), this.alert.alarmedVillages(), this.episodes.actorIds());
            if (this.foodReserves != null) {
                this.foodReserves.tick(currentTick);
            }
            final Set<ActorId> requested = this.requests.activeActorIds();
            // A go-to that arrived this pass keeps its resident at the goal for the player (API 2.12).
            this.goalWaits.tick(currentTick, capture, this.alert.alarmedVillages(), this.episodes.actorIds(), requested);
            this.greetings.tick(currentTick, capture, this.engagements, union(union(this.episodes.actorIds(), requested),
                union(this.driven, this.encounters.guests().actors())));
            // Encounters start only between idle or roaming residents, so a hold never leaves a task pending.
            this.encounters.tick(currentTick, capture, this.alert.alarmedVillages(), this.episodes.actorIds(), this.busyForEncounters());
            // Travelling traders: trips advance, and a trader with a body is put under its trip's hold before holds take effect.
            this.traders.tick(currentTick, capture, this.alert.alarmedVillages(), this.episodes.actorIds(),
                this.busyForEncounters().keySet(), this.neighbourTrades.activeActorIds());
            // Residents of a forgotten village on their way to another: held, and walked on the same road.
            this.relocations.tick(currentTick, capture);
            final Set<ActorId> engaged = union(this.engagements.activeActorIds(), requested);
            this.holds.preempt(engaged, currentTick);
            final Set<ActorId> reflexing = this.episodes.actorIds();
            final Set<ActorId> bedHeld = this.rhythm.bedHeld();
            this.watch.tick(currentTick, capture);
            this.calls.tick(currentTick, capture, this.watch.sightings(), this.episodes.episodes());
            final VillagerGuardResponseCoordinator.ResponseSummary response = this.guardResponse.tick(
                currentTick, capture, this.episodes.episodes(), union(union(engaged, bedHeld), this.guardPosts.activeActorIds())
            );
            final VillagerVillageAlert.AlertSummary alerts =
                this.alert.update(currentTick, this.capture, response.villages(), this.episodes.episodes(), this.raids.tick(this.capture));
            // The alert's overlay again, so the guards it just called up count as on duty this pass:
            // a guard whose shift ends during an alarm keeps its post instead of losing it for one pass.
            final VillagerResidentCapture duty = this.alert.overlay(this.capture, this.gatherBuildings::has);
            this.dutyCapture = duty;
            if (duty.complete()) {
                this.storehouse.workRound.anchor(currentTick);
                this.gifts.workRound.anchor(currentTick);
                this.crafting.workRound.anchor(currentTick);
                this.smelting.workRound.anchor(currentTick);
            }
            this.rally.tick(currentTick, this.capture, this.alert.alarmedVillages(), village -> java.util.Optional
                .ofNullable(this.capture.villages().get(village))
                .map(found -> this.watch.threats(village, found.center())).orElse(java.util.List.of()));
            for (ActorId actorId : this.guardPosts.tick(
                currentTick, duty, this.alert.alarmedVillages(), this.episodes.episodes(), bedHeld
            )) {
                this.guards.preempt(actorId, currentTick);
            }
            for (ActorId actorId : this.ladderPrep.tick(
                currentTick, duty, this.alert.alarmedVillages(),
                union(union(engaged, reflexing), union(bedHeld, this.guardPosts.activeActorIds()))
            )) {
                this.guards.preempt(actorId, currentTick);
            }
            for (ActorId actorId : this.doorways.tick(
                currentTick, duty, this.alert.alarmedVillages(),
                union(union(union(engaged, reflexing), union(bedHeld, this.guardPosts.activeActorIds())),
                    union(union(this.ladderPrep.activeActorIds(), this.shelter.activeActorIds()), this.working()))
            )) {
                this.preemptWork(actorId, currentTick);
            }
            // Who drives whom, by owner, in the order the economy's owners run; each sees every earlier one as busy.
            final java.util.Map<String, Set<ActorId>> holders = new java.util.LinkedHashMap<>();
            // One whose turn after the wake has not come asks no walk yet.
            holders.put("waiting its turn after the wake", waking);
            holders.put("trapped where it stands", trappedHeld);
            // Named before the meal breaks, so that a line says "the edge of starving" and not "meal" of one with nothing to eat.
            holders.put("the edge of starving", this.upkeep.edgeActorIds());
            // One that starves with nothing to eat is on a break too, but the owners whose work gets food may still have
            // it: gathering seed and berries, picking food up, baking and field work. Every later owner sees it as busy.
            final Set<ActorId> starving = this.upkeep.starvingActorIds();
            // While everyone who farms for a village is at the edge, or nobody farms for it, one who is not at the edge harvests and bakes.
            this.edgeStandIns.tick(duty, this.upkeep.atTheEdgeActorIds(), starving, village -> this.farms.fieldLevels(village).length > 0);
            this.farms.harvestStandIns(this.edgeStandIns.standIns());
            this.crafting.standInBakers(Set.copyOf(this.edgeStandIns.standIns().values()));
            // A stand-in's and a hunter's food goes first to those at the edge.
            final Map<ActorId, Set<ActorId>> fedFirst = new java.util.HashMap<>(this.famineHunt.feeds(duty, this.upkeep.atTheEdgeActorIds()));
            fedFirst.putAll(this.edgeStandIns.feeds());
            this.gifts.feedFirst(fedFirst);
            holders.put("meal", this.upkeep.allowingFoodWork(this.upkeep.eatingActorIds()));
            // Whoever stands down in a pit or in a hole gets no errand: each would only fail, and its way out comes first.
            holders.put("its way out of a pit or a hole", this.pitExit.standingActorIds());
            holders.put("stepping out of a block that hurts it", this.harmfulGround.activeActorIds());
            holders.put("its way down from a perch", this.perchExit.perchedActorIds());
            // One already walking home, or between two legs up its quarry's stair, is nobody else's this pass: a pickup or
            // a chest trip begun now would take it off its way (live 2026-11-12: a miner called up his stair was at its
            // bottom again by the next call).
            final Set<ActorId> walkingHome = this.callHome.activeActorIds();
            holders.put("the walk home", union(walkingHome, this.rhythm.activeActorIds()));
            holders.put("engaged", engaged);
            holders.put("reflex", reflexing);
            holders.put("bed", bedHeld);
            holders.put("guard post", this.guardPosts.activeActorIds());
            holders.put("ladder", this.ladderPrep.activeActorIds());
            holders.put("doorway", this.doorways.activeActorIds());
            holders.put("shelter", this.shelter.activeActorIds());
            holders.put("field work", this.working());
            // A pickup walk from the last tick still holds its resident's navigation. A seedless farmer
            // gathers seed before berries: its fields feed the village longer than a bush does.
            // A chest trip, hand-over or trade from the last tick holds its navigation too (live 2026-11-13: Amara's grass
            // breaks were refused actor_navigation_active more often than they began).
            final Set<ActorId> onAnErrand = union(union(this.gleaning.activeActorIds(), this.storehouse.activeActorIds()),
                union(this.gifts.activeActorIds(), this.neighbourTrades.activeActorIds()));
            this.seeds.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makersBesides(this.seeds)), onAnErrand));
            holders.put("seeds", this.seeds.activeActorIds());
            // A crop farmer with a farm plot to build builds it rather than pick berries, unless it needs food.
            final Set<ActorId> plotFarmers = new HashSet<>(this.farmBuilding.plotFarmers(duty));
            plotFarmers.removeIf(actorId -> this.wishlists.wishes(actorId).value().orElse(java.util.List.of()).stream()
                .anyMatch(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED
                    && wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD));
            this.berries.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(union(held(holders), this.makersBesides(this.berries)), onAnErrand), plotFarmers));
            holders.put("berries", this.berries.activeActorIds());
            // Fishing is food work: one who only starves may fish; nobody at the edge does.
            this.fishing.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand),
                this.upkeep.atTheEdgeActorIds(), key -> java.util.Optional.ofNullable(duty.villages().get(key))
                    .map(village -> (int) village.defendedArea().radiusBlocks()).orElse(0));
            holders.put("fishing", this.fishing.activeActorIds());
            this.hay.tick(currentTick,duty,this.alert.alarmedVillages(),
                union(union(held(holders),this.makers()),onAnErrand));
            holders.put("collecting hay",this.hay.activeActorIds());
            this.deadBushes.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            holders.put("sticks", this.deadBushes.activeActorIds());
            this.cobwebs.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            holders.put("string", this.cobwebs.activeActorIds());
            this.flowers.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            holders.put("flowers", this.flowers.activeActorIds());
            this.vines.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            holders.put("vines", this.vines.activeActorIds());
            this.farPlants.schedule(currentTick, duty, this.alert.alarmedVillages(), Bukkit::getCurrentTick,
                () -> !this.serverStopping && this.parking.active() && !this.rest.resting(),
                this.afterTick);
            this.caveCobwebs.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            this.caveCensus.admit(currentTick, duty, Bukkit::getCurrentTick,
                () -> !this.serverStopping && this.parking.active() && !this.rest.resting(),
                this.afterTick);
            holders.put("cave cobwebs", this.caveCobwebs.activeActorIds());
            this.gleaning.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.makers()), onAnErrand));
            holders.put("pickup", this.gleaning.activeActorIds());
            // A resident that just broke a barricade block picks it up rather than walk to a chest for another.
            // A hill farmer's errands are bundled: a round at the chests before it goes down, no trip from its field.
            this.hillErrands.tick(currentTick, duty, village -> this.chestReads.level(village,
                java.util.Optional.ofNullable(this.capture.villages().get(village)).map(found -> found.center().getBlockY()).orElse(0)),
                key -> java.util.stream.IntStream.concat(java.util.Arrays.stream(this.farms.fieldLevels(key)),
                    this.farmBuilding.workingLevel(key).stream()).toArray(),
                starving,
                actorId -> this.wishlists.wishes(actorId).value().orElse(java.util.List.of()).stream()
                    .anyMatch(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED),
                this.storehouse::unservedAt);
            this.hoeWishes.tick(currentTick, duty);
            // A village with someone starving and no food at all kills one animal beyond the herd it keeps.
            this.famineHunt.tick(currentTick, duty, key -> this.reliefFacts.famine(key, duty), this.upkeep.atTheEdgeActorIds(),
                this.alert.alarmedVillages(), union(held(holders), this.makers()));
            holders.put("hunting", this.famineHunt.activeActorIds());
            // This hunt's Core combat episode reserves the guard against other owners, not itself.
            final var huntHolders = new java.util.LinkedHashMap<>(holders);
            huntHolders.put("reflex", this.stringHunt.otherReflexOwners(this.episodes.episodes()));
            this.stringHunt.tick(currentTick, duty, this.gatherString, this.alert.alarmedVillages(),
                union(union(held(huntHolders), this.makers()), union(this.guardResponse.dispatchedGuards(), onAnErrand)),
                union(starving, this.upkeep.atTheEdgeActorIds()));
            holders.put("hunting spiders for string", this.stringHunt.activeActorIds());
            // Home with a harvest, a hill farmer stores it before its round takes anything and before it goes to bed.
            this.hillHarvest.tick(currentTick, duty, this.hillErrands.atHomeSince(), this.alert.alarmedVillages(),
                union(held(holders), this.makers()));
            holders.put("storing its harvest", this.hillHarvest.activeActorIds());
            // A free, fed resident may visit a bed with an overdue replacement.
            this.bedside.tick(currentTick, duty, union(this.upkeep.atTheEdgeActorIds(), starving),
                union(union(held(holders), this.makers()), union(onAnErrand, this.working())));
            holders.put("standing by a bed for its replacement", this.bedside.activeActorIds());
            // One behind its own still-shut door is sent nowhere, not even for food, until the door is open: every walk fails.
            // A resident a request drives stays busy for both though on a meal break: the meal checks now check it, and the
            // request runner still has it (villagers-review, third look, 2026-11-15).
            // A handover or trade from the previous pass already owns both participants.
            // Sending a receiver to a chest while the giver approaches invalidates that delivery.
            this.storehouse.tickWithExchangeHolds(currentTick, duty, this.alert.alarmedVillages(),
                union(union(this.upkeep.notEating(union(union(held(holders), this.makers()), this.guardPosts.pickingUpBarricade(currentTick))),
                    union(this.hillErrands.noTrip(), this.guardPosts.shutIn())), requested),
                this.gifts.activeActorIds(), this.neighbourTrades.activeActorIds());
            holders.put("storehouse", this.storehouse.activeActorIds());
            final Set<ActorId> plotStepEnded = duty.complete() ? this.farmBuilding.settleSteps(currentTick) : Set.of();
            // Trades tick later, but a trade accepted on the previous pass still owns its parties now.
            final Set<ActorId> giftsBusy = union(this.neighbourTrades.activeActorIds(),
                union(union(this.upkeep.notEating(union(held(holders), this.makers())), this.guardPosts.shutIn()), requested));
            this.gifts.tick(currentTick, duty, this.alert.alarmedVillages(), giftsBusy,
                plotStepEnded, this.construction::penMaterialWishes, this.fishing::wishes);
            // The talk endings read a free giver as the hand-overs do (villagers-review on c310e345).
            this.lastGiftsBusy = giftsBusy;
            holders.put("hand-over", this.gifts.activeActorIds());
            // After the storehouse and the neighbours have had their turn: a chest trip for food beats a walk home.
            final java.util.Map<String, Set<ActorId>> besidesTheWalk = new java.util.LinkedHashMap<>(holders);
            besidesTheWalk.remove("the walk home");
            // One that has begun its village's farm plot stays by it: the plot lies beyond the wall, so a call home between
            // two of its steps would walk it off and the plot would never be built. But one at the edge of starving
            // builds no more, and is called home like any other.
            final Set<ActorId> stayingAtPlot = new HashSet<>(this.farmBuilding.plotBuilders(duty));
            stayingAtPlot.removeAll(this.upkeep.edgeActorIds());
            this.callHome.tick(currentTick, duty, starving, this.alert.alarmedVillages(),
                union(union(held(besidesTheWalk), this.makers()), stayingAtPlot));
            holders.put("the walk home", this.callHome.activeActorIds());
            // Trades start only between residents free as for an encounter, after hand-overs have had their turn.
            final VillagerInterruptibleWork tradeWork = this.tradeWork();
            // A visiting trader is under its trip's own hold, which keeps its village's routines off it, not trades.
            final Set<ActorId> tradeBusy = new HashSet<>(this.busyForTrades(union(held(holders), this.makers()), tradeWork));
            tradeBusy.removeAll(this.traders.visitors().keySet());
            // A granted plot turn owns the next free field-work boundary. Existing trade walks
            // settle inside the trade coordinator, and a starving farmer can still seek food.
            tradeBusy.addAll(this.farmBuilding.plotTurnHeldFromTrade(starving, this.upkeep.edgeActorIds()));
            final VillagerNeighbourTrades.Summary deals = this.neighbourTrades.tick(currentTick, duty, this.alert.alarmedVillages(),
                reflexing, tradeBusy, tradeWork);
            holders.put("a trade", this.neighbourTrades.activeActorIds());
            // Builders whose walk or step runs in Core hold their route; a crafter among them waits (live 2026-10-28).
            final Set<ActorId> building = union(this.construction.activeActorIds(), this.farmBuilding.activeActorIds());
            final java.util.Map<String, Set<ActorId>> heldBy = new java.util.LinkedHashMap<>(holders);
            heldBy.put("smelting", this.smelting.activeActorIds());
            heldBy.put("building", building);
            this.crafting.drivenBy(actorId -> heldBy.entrySet().stream().filter(entry -> entry.getValue().contains(actorId))
                .map(java.util.Map.Entry::getKey).findFirst());
            this.crafting.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(holders), this.smelting.activeActorIds()), building));
            holders.put("crafting", this.crafting.activeActorIds());
            holders.put("starving", starving);
            this.smelting.tick(currentTick, duty, this.alert.alarmedVillages(), union(held(holders), building));
            holders.put("smelting", this.smelting.activeActorIds());
            this.construction.build(currentTick, duty,
                unionKeys(this.alert.alarmedVillages(), this.errandHolds.villages(VillagerErrandHolds.BUILDING)), holders, this.repairWork());
            // Building its village's farm plot is food work: a farmer that starves with nothing to eat may still be given
            // it (live 2026-11-12: three villages' plots waited fifty times for "a farmer … driven by starving", and with
            // no field the village had no way to feed it).
            final java.util.Map<String, Set<ActorId>> plotHolders = new java.util.LinkedHashMap<>(holders);
            // One at the edge of starving builds nothing either (it stops and waits).
            plotHolders.put("starving", this.upkeep.edgeActorIds());
            // Seed for the field a village already has comes before another plot (live 2026-11-12: Clara built a plot
            // step after step, never free at a seed check, and starved beside 42 cells of bare dirt with no seed).
            plotHolders.put("gathering seed first", this.seeds.seedFirst());
            plotHolders.put("its round at the chests", this.hillErrands.morningRound());
            // A baker a resident's food need waits on goes to the table, not to the plot (Minds, as director, 2026-11-15).
            plotHolders.put("baking for a resident's need", this.crafting.bakersOwed());
            final Set<ActorId> penFarmTurn = new HashSet<>(this.construction.penFarmTurn());
            if (!penFarmTurn.isEmpty()) penFarmTurn.removeAll(hungryFarmers.get());
            plotHolders.put("ready animal pen", penFarmTurn);
            this.farmBuilding.tick(currentTick, duty, this.alert.alarmedVillages(), plotHolders);
            // A village with no plot to be had near its height has its garden ground read and said; nothing is tilled yet.
            if (currentTick >= this.nextChestSayTick) {
                // Once a state: a village's work waiting on chests nobody stands near is said, not left to look like a fault.
                this.nextChestSayTick = currentTick + 200L;
                this.chestReads.say(duty.villages().keySet());
            }
            this.gardens.tick(currentTick, duty, this.farmBuilding::nothingNearHome, this.farmBuilding::reach, this.keepClear::ofGardens,
                // The village's own rule for how many field cells its residents need, less what it has near home.
                key -> (int) duty.residents().stream().filter(view -> view.villageKey().equals(key)).count()
                    * VillagerFarmBuilding.FIELD_CELLS_PER_RESIDENT - this.farms.nearFieldCells(key),
                key -> this.gatherBuildings.surveyed(key).stream().map(house -> new int[] {
                    (int) Math.floor(house.minimum().x()), (int) Math.floor(house.minimum().z()),
                    (int) Math.floor(house.maximum().x()), (int) Math.floor(house.maximum().z())}).toList());
            // The plan's level cells are tilled by the village's farmers and handed to the field work as wheat cells.
            this.gardenTilling.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(held(plotHolders), this.makers()), union(this.working(), this.storehouse.activeActorIds())), this.gardens::plan,
                (village, cell) -> this.farms.adopt(village.key(), List.of(new VillagerFarmCell(village.world().getUID(), cell.x(), cell.y(), cell.z())),
                    VillagerCropKind.WHEAT));
            this.lastHolders = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(holders));
            this.gear.tick(currentTick, duty, reflexing);
            final VillagerMealBreaks.UpkeepSummary upkeep =
                // A request exempts nobody from the meal checks, so its hunger ends it (villagers-review, second look,
                // 2026-11-15); only a conversation's hold and a bed do.
                this.upkeep.tick(currentTick, this.reconciler.interactions(duty), this.episodes.episodes(), union(this.engagements.activeActorIds(), bedHeld));
            for (ActorId actorId : upkeep.mealsStarted()) {
                this.guards.preempt(actorId, currentTick);
                this.preemptWork(actorId, currentTick);
            }
            // Other owners' work a hold or resident request does not interrupt; both refuse those residents resident_busy.
            final Set<ActorId> othersButStarving = union(union(union(this.upkeep.allowingFoodWork(this.upkeep.eatingActorIds()), this.callHome.activeActorIds()),
                union(this.guardPosts.activeActorIds(), this.ladderPrep.activeActorIds())),
                union(union(this.doorways.activeActorIds(), this.gleaning.activeActorIds()),
                    union(union(this.storehouse.activeActorIds(), union(this.gifts.activeActorIds(), this.neighbourTrades.activeActorIds())),
                        this.makers())));
            final Set<ActorId> others = union(othersButStarving, this.upkeep.starvingActorIds());
            // A body lying in a bed that no bed entry of this run holds, though awake by its day (one that lay there over a
            // restart), is stood up before any owner walks it: Core plans a sleeper's walk from the top of the bed.
            if (currentTick >= this.nextLyingCheckTick) {
                this.nextLyingCheckTick = currentTick + LYING_CHECK_TICKS;
                this.lyingAwake.clear();
                for (VillagerResidentView view : duty.residents()) {
                    if ((view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE)
                        && !bedHeld.contains(view.actorId()) && !this.rhythm.standUp(view.actorId())) {
                        this.lyingAwake.add(view.actorId());
                    }
                }
            }
            // Whoever stands in a hole is nobody's errand, walk or work until it is out, a failed try at its way out
            // included; only the way out itself, which is asked with the set before this one, may have it. One down in
            // its village's own pit may be the pit's digger, and is kept only from errands (the holders above).
            // Hunger keeps nobody in a hole, in leaves or on a perch: a way out is no work, and one that starves there has no way
            // to food but out (Minds, as director, 2026-11-15: Fallowmere's Margaret starved on a ledge, and every exit counted
            // her busy). The other owners still hold a resident from its way out.
            final Set<ActorId> othersButHunger = union(union(union(this.callHome.activeActorIds(), this.guardPosts.activeActorIds()),
                union(this.ladderPrep.activeActorIds(), this.doorways.activeActorIds())),
                union(union(this.gleaning.activeActorIds(), this.storehouse.activeActorIds()),
                    union(union(this.gifts.activeActorIds(), this.neighbourTrades.activeActorIds()), this.makers())));
            final Set<ActorId> freeForExit = union(union(union(engaged, reflexing), othersButHunger),
                union(union(this.lyingAwake, waking), trappedHeldFromExits));
            final Set<ActorId> withheld = union(union(union(union(freeForExit, others), trappedHeld), this.pitExit.inHoleActorIds()),
                this.hillHarvest.activeActorIds());
            this.perchExit.withholdFromWork(withheld, duty);
            final boolean admitGuard = this.guardSubmissionTurn;
            this.guardSubmissionTurn = !this.guardSubmissionTurn;
            // A guard standing in for its village's harvest and bread, or standing by a bed, walks no patrol meanwhile
            // (Minds, 2026-11-14, as director: a village of guards only feeds itself and gets its replacements so).
            final Set<ActorId> offPatrol = union(
                union(Set.copyOf(this.edgeStandIns.standIns().values()), this.bedside.activeActorIds()),
                this.stringHunt.activeActorIds());
            offPatrol.stream().filter(this.guards.activeActorIds()::contains).toList()
                .forEach(actorId -> this.guards.preempt(actorId, currentTick));
            final VillagerGuardPatrolCoordinator.PatrolSummary patrols = this.guards.tick(
                currentTick, duty, union(union(union(this.rhythm.activeActorIds(), bedHeld), withheld), union(offPatrol, this.guardResponse.dispatchedGuards())), admitGuard
            );
            final Set<ActorId> routines = union(
                union(this.guards.activeActorIds(), this.rhythm.activeActorIds()), withheld
            );
            final VillagerShelterCoordinator.ShelterSummary sheltering = this.shelter.tick(
                currentTick, duty, routines, this.working(), this.alert.alarmedVillages()
            );
            for (ActorId actorId : sheltering.takeovers()) {
                this.preemptWork(actorId, currentTick);
            }
            final Set<ActorId> notWorking =
                union(union(routines, this.shelter.activeActorIds()), this.roam.activeActorIds());
            // Whoever stands down in a dirt pit walks out, digging where no way leads, before any work is asked of it.
            final Set<ActorId> beforeWork = union(union(freeForExit, this.shelter.activeActorIds()), this.working());
            // A body trapped crawling is the hole's to free too: its way out breaks only natural ground and leaves, never a
            // fixture (live 2026-11-15: Leon, crawling in a leaf pocket under the tree he felled, was held from every exit
            // and waited an hour, though the leaves round his head were the way out).
            this.pitExit.tick(currentTick, duty, beforeWork);
            // Whoever stands inside leaves breaks them first; a walk asked of it only fails.
            this.leafEscape.tick(currentTick, duty, union(beforeWork, this.pitExit.activeActorIds()));
            // Whoever stands in a berry bush, fire or the like steps out of it, unless a way out of a hole or leaves has it.
            this.harmfulGround.tick(currentTick, duty, this.drivenBeforeHarmfulGround(beforeWork));
            // Whoever stands on a roof or ledge with no way down within its safe drop is walked down by one deeper drop.
            this.perchExit.tick(currentTick, duty, union(union(union(beforeWork, this.pitExit.activeActorIds()), this.leafEscape.activeActorIds()),
                this.trapped.trappedActorIds()));
            // No field work is asked of a resident down in a pit or inside leaves: its way out comes first.
            final Set<ActorId> stranded = union(union(this.pitExit.standingActorIds(), this.leafEscape.standingActorIds()),
                this.perchExit.perchedActorIds());
            // A feature visit gives way to field work and felling, whose coordinators end it (claim).
            final Set<ActorId> routinesAndShelter = union(routines, this.shelter.activeActorIds());
            if (duty.complete()) {
                this.quarry.settleApproaches(currentTick);
            }
            // Field work gets food, so a farmer that starves with nothing to eat may still be given it.
            // Scheduled duty can be active before the body finishes leaving its bed.
            final Set<ActorId> restingFarmers = union(bedHeld, this.lyingAwake);
            final Set<ActorId> farmBusy = union(union(union(this.guards.activeActorIds(),
                union(this.rhythm.activeActorIds(), restingFarmers)),
                union(union(engaged, reflexing), union(union(othersButStarving, waking), trappedHeld))),
                union(union(union(this.shelter.activeActorIds(), this.working()), stranded),
                    union(union(this.hillErrands.morningRound(), this.crafting.bakersOwed()),
                        union(union(this.farmBuilding.plotTurn(), this.gifts.activeActorIds()), penFarmTurn))));
            final VillagerFarmWorkCoordinator.FarmSummary farming = this.farms.tick(
                currentTick, duty, farmBusy, reflexing, !admitGuard
            );
            final VillagerForestWorkCoordinator.ForestSummary foresting = this.forests.tick(
                currentTick,duty,union(union(routinesAndShelter,union(this.otherFieldWork(false),this.mounts.activeActorIds())),union(stranded,this.crafting.bakersOwed())),reflexing,
                !admitGuard&&farming.started()==0,this.alert.alarmedVillages(),union(this.upkeep.atTheEdgeActorIds(),this.upkeep.starvingActorIds())
            );
            final VillagerHerdWorkCoordinator.HerdSummary herding = this.herds.tick(
                currentTick, duty, union(union(notWorking, this.working()), stranded), reflexing,
                !admitGuard && farming.started() == 0 && foresting.started() == 0
            );
            this.mounts.tick(currentTick,duty,this.livestockWork,
                union(union(notWorking,this.otherFieldWork()),union(stranded,this.farmBuilding.plotFarmers(duty))),this.alert.alarmedVillages(),
                !admitGuard && farming.started()==0 && foresting.started()==0 && herding.started()==0);
            this.saddling.tick(currentTick,duty,this.livestockWork,
                union(union(union(notWorking,this.otherFieldWork()),union(stranded,this.farmBuilding.plotFarmers(duty))),this.mounts.activeActorIds()),
                this.alert.alarmedVillages(),!admitGuard && farming.started()==0 && foresting.started()==0 && herding.started()==0);
            // A miner that starves is busy for every owner, but the quarry may have it to put a missing stair tread back; and
            // where its village's plots wait on dirt and it holds none, digging is food work (Minds, as director, 2026-11-14).
            this.quarry.repairOnly(this.dirtFoodWork.minersBarredFromDigging(this.upkeep.starvingActorIds(), duty));
            // Who is on which errand beyond the wall, for a death; and an errand held after a death is not started, as in an alarm.
            this.errandHolds.on(this.quarry.activeActorIds(), VillagerErrandHolds.QUARRY, currentTick);
            this.errandHolds.on(this.dirtPit.activeActorIds(), VillagerErrandHolds.DIRT_PIT, currentTick);
            this.errandHolds.on(this.traders.visitors().keySet(), VillagerErrandHolds.TRADE, currentTick);
            this.errandHolds.on(this.construction.activeActorIds(), VillagerErrandHolds.BUILDING, currentTick);
            // Each part of what keeps a miner from the quarry, by name, for its idle line.
            final java.util.Map<String, Set<ActorId>> minerHeldBy = new java.util.LinkedHashMap<>();
            minerHeldBy.put("guard work", this.guards.activeActorIds());
            minerHeldBy.put("its day's rhythm", this.rhythm.activeActorIds());
            minerHeldBy.put("a hold or request", engaged);
            minerHeldBy.put("a reflex", reflexing);
            minerHeldBy.put("waiting its turn after the wake", waking);
            minerHeldBy.put("being freed", trappedHeld);
            minerHeldBy.put("shelter", this.shelter.activeActorIds());
            minerHeldBy.put("a meal", this.upkeep.allowingFoodWork(this.upkeep.eatingActorIds()));
            minerHeldBy.put("the walk home", this.callHome.activeActorIds());
            minerHeldBy.put("a guard post", this.guardPosts.activeActorIds());
            minerHeldBy.put("doorways or ladders", union(this.doorways.activeActorIds(), this.ladderPrep.activeActorIds()));
            minerHeldBy.put("gleaning", this.gleaning.activeActorIds());
            minerHeldBy.put("a chest trip", this.storehouse.activeActorIds());
            minerHeldBy.put("a hand-over or trade", union(this.gifts.activeActorIds(), this.neighbourTrades.activeActorIds()));
            // Each maker by its own name (live 2026-11-15: Sandwall's miner was said 17 times to be held by "crafting or
            // smelting" while it was mending the ground at a sand pit, which is construction).
            minerHeldBy.put("crafting", this.crafting.activeActorIds());
            minerHeldBy.put("smelting", this.smelting.activeActorIds());
            minerHeldBy.put("building or repair", this.construction.activeActorIds());
            minerHeldBy.put("a farm plot", this.farmBuilding.activeActorIds());
            minerHeldBy.put("tilling a garden", this.gardenTilling.activeActorIds());
            minerHeldBy.put("gathering seeds or berries", union(this.seeds.activeActorIds(), this.berries.activeActorIds()));
            minerHeldBy.put("other work", this.working());
            minerHeldBy.put("a way out", stranded);
            minerHeldBy.put("a morning round", this.hillErrands.morningRound());
            this.quarry.drivenBy(actorId -> minerHeldBy.entrySet().stream().filter(entry -> entry.getValue().contains(actorId))
                .map(java.util.Map.Entry::getKey).findFirst());
            // A stroll is no reason not to dig: the quarry ends it before the miner's walk, as field work and felling do (live
            // 2026-11-15: five miners were found idle 43 times in twenty minutes, each "driven by" a stroll).
            // The mountain trip has its miner before the quarry, which sees a miner away as busy; its own trips are not busy to it.
            final Set<ActorId> mountainBusy = new HashSet<>(union(farmBusy, reflexing));
            mountainBusy.removeAll(this.mountain.activeActorIds());
            // Quarry and dirt pit digging do not hold a miner from its mountain trip: setting out ends their step.
            mountainBusy.removeAll(this.quarry.activeActorIds());
            mountainBusy.removeAll(this.dirtPit.activeActorIds());
            this.mountain.tick(currentTick, duty, unionKeys(this.alert.alarmedVillages(), this.errandHolds.villages(VillagerErrandHolds.QUARRY)),
                mountainBusy);
            this.quarry.tick(currentTick, duty, unionKeys(this.alert.alarmedVillages(), this.errandHolds.villages(VillagerErrandHolds.QUARRY)),
                union(farmBusy, reflexing));
            // The dirt pit takes the miner only when the quarry has no step for it, or the stand-in.
            // Nor a crafter with an order in hand: it waits at home for its materials, which a neighbour brings to it.
            this.pitGround.tick(currentTick);
            this.houseGaps.tick(currentTick, duty);
            this.lavaCover.tick(currentTick, duty, union(farmBusy, reflexing));
            this.logStripping.tick(currentTick, duty, union(union(farmBusy, reflexing), this.lavaCover.activeActorIds()));
            // Where the pit yields what an unbuilt plot waits on, digging it is food work: one who starves short of the edge
            // may dig, unless something besides its hunger keeps it (Minds, as director, 2026-11-14).
            final Set<ActorId> starvingNow = this.upkeep.starvingActorIds();
            final Set<ActorId> mayDigStarving = new HashSet<>(starvingNow);
            mayDigStarving.removeAll(this.dirtFoodWork.pitDiggersBarred(starvingNow, duty, this.dirtPit.pits(),
                key -> this.farmBuilding.frameWait(key).isPresent()));
            final Set<ActorId> pitBusy = union(union(union(notWorking, this.working()), reflexing), this.crafting.orderHolders());
            final Set<ActorId> otherwiseBusy = union(union(union(farmBusy, this.roam.activeActorIds()), union(this.lyingAwake,
                this.pitExit.inHoleActorIds())), union(union(this.hillHarvest.activeActorIds(), this.perchExit.perchedActorIds()),
                this.crafting.orderHolders()));
            mayDigStarving.removeAll(otherwiseBusy);
            pitBusy.removeAll(mayDigStarving);
            // A closed shared turn should not send a free forester with a mature bill to the pit before its next look.
            pitBusy.addAll(this.forests.deferredDirtPitWorkers(currentTick, duty));
            pitBusy.addAll(this.fishing.deferredDirtPitWorkers());
            // A miner between two quarry steps is at its quarry work, not free for the pit (live 2026-11-29 on the test server: Dean was
            // taken from the stair's foot to the dirt pit 170 blocks off each time a quarry step failed or ended).
            pitBusy.addAll(this.quarry.sessionActorIds());
            this.dirtPit.tick(currentTick, duty, unionKeys(this.alert.alarmedVillages(), this.errandHolds.villages(VillagerErrandHolds.DIRT_PIT)),
                pitBusy);
            // Who drives a resident that stands outside its village's height band, said once an owner (Quentin's fall, 2026-11-15).
            final java.util.Map<String, Set<ActorId>> offLevelOwners = new java.util.LinkedHashMap<>();
            offLevelOwners.put("the quarry", this.quarry.activeActorIds());
            offLevelOwners.put("a mountain trip", this.mountain.activeActorIds());
            offLevelOwners.put("the dirt pit", this.dirtPit.activeActorIds());
            offLevelOwners.put("leisure", this.leisure.activeActorIds());
            offLevelOwners.put("a stroll", this.roam.activeActorIds());
            offLevelOwners.put("a hill harvest", this.hillHarvest.activeActorIds());
            offLevelOwners.put("a way out of a hole", this.pitExit.inHoleActorIds());
            offLevelOwners.put("a way down from a perch", this.perchExit.perchedActorIds());
            offLevelOwners.put("a player's request", requested);
            offLevelOwners.put("farm work", this.farms.activeActorIds());
            offLevelOwners.put("forest work", this.forests.activeActorIds());
            offLevelOwners.put("herding", this.herds.activeActorIds());
            offLevelOwners.put("building", union(this.construction.activeActorIds(), this.farmBuilding.activeActorIds()));
            offLevelOwners.put("a trader's trip", this.traders.activeActorIds());
            offLevelOwners.put("a journey to a new village", this.relocations.activeActorIds());
            // Every owner the pass named, so that "no owner" means none (villagers-review on 98ed00f).
            holders.forEach(offLevelOwners::putIfAbsent);
            // The stroll owner walks back to the level only a resident none of these owners drives, and no miner between two
            // quarry steps, which stands at its work ("Stroll and leisure").
            this.roam.drivenByOwners(union(union(held(offLevelOwners), held(minerHeldBy)), this.quarry.sessionActorIds()));
            minerHeldBy.forEach(offLevelOwners::putIfAbsent);
            this.offLevel.look(duty, offLevelOwners);
            final boolean workStarted = farming.started() + foresting.started() + herding.started() > 0;
            // Nobody is sent to stand by a growing field: an idle resident goes on to leisure or a stroll (
            // "Stroll and leisure"; live 2026-11-29 on the test server, residents stood five to seven minutes on field cells). Crops
            // grow with nobody near (VillagerUnattendedGrowth), and a farmer walks out to a field that is not loaded when it
            // has no other field work (VillagerFarFieldOutings). Only a farmer between two patches of work at such a far
            // field is kept from leisure and the stroll below, which would walk it home before the field is done.
            // Guest bedding is each resident's own work, after food, duty and village work, before leisure.
            this.upkeep.atTheEdgeActorIds().forEach(actor -> {
                this.guestBedCrafting.preempt(actor, currentTick);
                this.guestBeds.preempt(actor, currentTick);
            });
            final Set<ActorId> guestBusy = union(union(union(held(holders), routines), this.shelter.activeActorIds()),
                union(union(this.working(), this.diggers()), this.upkeep.starvingActorIds()));
            this.guestBedCrafting.tick(currentTick, duty, this.alert.alarmedVillages(), guestBusy);
            holders.put("crafting its guest bedding", this.guestBedCrafting.activeActorIds());
            this.guestBeds.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(guestBusy, this.guestBedCrafting.activeActorIds()));
            holders.put("placing its guest bedding", this.guestBeds.activeActorIds());
            // routines/withheld include this owner's own claim through makers(); derive its blockers
            // from actual other owners instead, retaining real overlapping holds and current field work.
            final Set<ActorId> otherMakers = union(union(this.crafting.activeActorIds(), this.smelting.activeActorIds()),
                union(union(this.construction.activeActorIds(), this.farmBuilding.activeActorIds()),
                    union(union(this.gardenTilling.activeActorIds(), this.seeds.activeActorIds()), this.berries.activeActorIds())));
            final Set<ActorId> personalOtherOwners = union(union(otherMakers, this.fieldWorkBesidesPersonal(true)),
                union(union(this.guards.activeActorIds(), this.rhythm.activeActorIds()),
                    union(union(this.shelter.activeActorIds(), this.upkeep.starvingActorIds()),
                        union(union(this.lyingAwake, trappedHeld), this.pitExit.inHoleActorIds()))));
            final Set<ActorId> personalBusy = personalStorageBusy(holders, this.personalStorage.activeActorIds(), personalOtherOwners);
            this.personalStorage.tick(currentTick, duty, this.alert.alarmedVillages(), personalBusy);
            holders.put("its personal home storage", this.personalStorage.activeActorIds());
            this.lastHolders = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(holders));
            // Free time with a friend or at a pastime (Villagers API 3.3), before the village roam, which then leaves them be.
            // Nor from a bed it stands by for a replacement, or from gathering string, sticks or a famine's kill (villagers-review,
            // 2026-11-15: a resident standing by a bed could be walked off and the bed's chunk unload).
            final Set<ActorId> gathering = union(union(this.bedside.activeActorIds(), this.deadBushes.activeActorIds()),
                union(union(this.cobwebs.activeActorIds(), this.famineHunt.activeActorIds()),
                    union(this.flowers.activeActorIds(), this.vines.activeActorIds())));
            this.leisure.tick(currentTick, duty, this.alert.alarmedVillages(),
                union(union(union(routines, this.shelter.activeActorIds()), this.working()),
                    union(union(this.farms.farFieldActorIds(), gathering), this.crafting.bakersOwed())));
            final VillagerFeatureRoamCoordinator.RoamSummary visits = this.roam.tick(
                currentTick,
                duty,
                union(union(union(union(routines, this.shelter.activeActorIds()), this.working()), this.farms.farFieldActorIds()),
                    union(bedHeld, union(this.leisure.activeActorIds(), this.crafting.bakersOwed()))),
                reflexing,
                !admitGuard && !workStarted, this.log.reportsRoamFeatureCount()
            );
            final VillagerDailyRhythmCoordinator.RhythmSummary rhythms = this.rhythm.tick(
                currentTick,
                duty,
                union(union(union(this.guards.activeActorIds(), union(this.roam.activeActorIds(), this.leisure.activeActorIds())), this.working()), withheld),
                reflexing
            );
            // A trade's exchange is Core's to carry out; the encounter's facing waits the second it takes.
            this.facing.tick(this.engagements.activeEngagements(), reflexing, union(requested, this.neighbourTrades.exchangingActorIds()));
            final Set<ActorId> drivenOtherwise = union(union(this.diggers(), union(this.rhythm.activeActorIds(), this.shelter.activeActorIds())),
                union(union(this.farms.carriedActorIds(), this.forests.carriedActorIds()), this.herds.carriedActorIds()));
            final Set<ActorId> guestWork = union(union(this.guestBedCrafting.activeActorIds(), this.guestBeds.activeActorIds()), this.personalStorage.activeActorIds());
            this.driven = union(union(others, drivenOtherwise), guestWork);
            this.drivenButStarving = union(union(othersButStarving, drivenOtherwise), guestWork);
            this.engagements.settle(this.holds.pending(this.engagements.activeActorIds()));
            ai.epic.villagers.population.VillagerReplacementSummary replacement = null;
            VillagerPopulationCoordinator.PopulationSummary fill = null;
            this.deathPlaces.tick(currentTick, this.capture.residents(), Bukkit::getWorld);
            this.errandHolds.tick(currentTick, this.capture);
            if (currentTick >= this.nextReplacementTick) {
                // Before anyone new comes: who an unpark could not bring back is tried again, and who Core lost is put back.
                this.parking.tick();
                this.lostResidents.tick(currentTick);
                replacement = this.replacements.tick();
                // A resident whose bed is gone is offered a free bed before a new character is made for it.
                this.lostBeds.run();
                fill = this.population.tick(replacement.attempted() == 0);
                this.nextReplacementTick = currentTick + REPLACEMENT_PERIOD_TICKS;
            } else if (this.replacements.preparingReplacement()) {
                replacement = this.replacements.tick();
            }
            this.log.roam(visits);
            this.log.pass(new VillagerRuntimeLog.Pass(
                reconciliation, patrols, rhythms, response, alerts, guardAreasSet, homesClaimed, upkeep,
                sheltering, farming,
                foresting, herding, visits, deals,
                fill, replacement,
                replacement == null ? this.replacements.pendingCount() : replacement.pending(),
                fill == null ? this.population.pendingCount() : fill.pendingProvisions()
            ));
            this.policyActivities.capture(currentTick, this.dutyCapture, this.lastHolders);
            this.lastPassEnded = currentTick;
        } catch (LinkageError | RuntimeException failure) {
            this.maintenance.suspend();
            this.dirtPit.suspendSurfaces();
            this.gleaning.suspendSurveys();
            this.fishing.suspendSurveys();
            this.homeLights.suspendSurveys();
            this.forests.suspendSurveys();
            this.featureSurveys.suspend();
            this.savedTrees.suspend();
            this.farPlants.clear();
            this.caveCensus.pause();
            this.construction.groundPreparations().clear();
            this.passesFailed++;
            this.plugin.getLogger().log(
                Level.SEVERE,
                "EpicAI Villagers runtime coordination failed; the next bounded pass will retry.",
                failure
            );
        }
    }

    /** Ends the resident's feature visit and its farm, forest and herd session, for an owner that takes it. */
    private void preemptWork(final ActorId actorId, final long currentTick) {
        this.stringHunt.preempt(actorId, currentTick);
        this.endStroll(actorId, currentTick);
        this.farms.preempt(actorId, currentTick);
        this.forests.preempt(actorId, currentTick);
        this.herds.preempt(actorId, currentTick);
        this.mounts.preempt(actorId,currentTick);
        this.saddling.preempt(actorId);
        this.fishing.preempt(actorId, currentTick);
        this.deadBushes.preempt(actorId, currentTick);
        this.cobwebs.preempt(actorId, currentTick);
        this.flowers.preempt(actorId, currentTick);
        this.vines.preempt(actorId, currentTick);
        this.hay.preempt(actorId,currentTick);
        this.caveCobwebs.preempt(actorId, currentTick);
        this.mountain.preempt(actorId, currentTick);
        if (this.guestBedCrafting != null) { this.guestBedCrafting.preempt(actorId, currentTick); }
        if (this.guestBeds != null) { this.guestBeds.preempt(actorId, currentTick); }
        if (this.personalStorage != null) { this.personalStorage.preempt(actorId, currentTick); }
    }

    /**
     * Wires every owner into the hold preemption: what each ends for a held resident, and, in the
     * order a pending code is chosen, which residents each still has (Villagers API 2.7). Shelter
     * needs no preempt: it releases every withheld resident on its own pass.
     */
    private VillagerHoldPreemption holdPreemption() {
        final java.util.LinkedHashMap<String, java.util.function.Supplier<Set<ActorId>>> finishing = new java.util.LinkedHashMap<>();
        finishing.put(VillagerHoldPreemption.REFLEX, this.episodes::actorIds);
        finishing.put("in_bed", this.rhythm::bedHeld);
        finishing.put(VillagerHoldPreemption.ON_DUTY, this::onRaidDuty);
        finishing.put("finishing_field_work", () -> union(union(this.farms.activeActorIds(), this.forests.activeActorIds()), this.herds.activeActorIds()));
        finishing.put("finishing_mount_attempt",this.mounts::activeActorIds);
        finishing.put("finishing_chest_trip", () -> union(this.storehouse.activeActorIds(), this.hillHarvest.activeActorIds()));
        finishing.put("finishing_pickup", this.gleaning::activeActorIds);
        finishing.put("finishing_hand_over", this.gifts::activeActorIds);
        finishing.put("finishing_trade", this.neighbourTrades::activeActorIds);
        finishing.put("finishing_craft", () -> union(union(this.crafting.activeActorIds(), this.smelting.activeActorIds()), this.guestBedCrafting.activeActorIds()));
        finishing.put("finishing_gathering", () -> union(this.seeds.activeActorIds(), this.berries.activeActorIds()));
        finishing.put("finishing_quarry_step", this.quarry::activeActorIds);
        finishing.put("finishing_pit_step", this.dirtPit::activeActorIds);
        // A hold waits for a cave trip to end, its walk back included, rather than leave its gatherer in the cave.
        finishing.put("finishing_cave_trip", this.caveCobwebs::activeActorIds);
        finishing.put("finishing_build", () -> union(union(this.construction.activeActorIds(), this.farmBuilding.activeActorIds()), union(this.guestBeds.activeActorIds(), this.personalStorage.activeActorIds())));
        finishing.put(VillagerEngagementRegistry.STOPPING, () -> union(union(this.guards.activeActorIds(), this.roam.activeActorIds()),
            union(this.rhythm.walkingHome(), this.shelter.activeActorIds())));
        return new VillagerHoldPreemption(java.util.List.of(
            this.guards::preempt, this::endStroll, this.farms::preempt, this.forests::preempt, this.herds::preempt,this.mounts::preempt,
            (actorId, tick) -> this.rhythm.preempt(actorId), this.storehouse::preempt, this.hillHarvest::preempt, this.bedside::preempt, this.famineHunt::preempt, this.stringHunt::preempt, this.gleaning::preempt,
            this.gifts::preempt, this.neighbourTrades::preempt, this.seeds::preempt, this.berries::preempt,
            this.crafting::preempt, this.smelting::preempt, this.guestBedCrafting::preempt, this.guestBeds::preempt, this.personalStorage::preempt, this.quarry::preempt, this.mountain::preempt, this.dirtPit::preempt, this.pitExit::preempt, this.leafEscape::preempt, this.perchExit::preempt, this.gardenTilling::preempt, this.construction::preempt,
            this.farmBuilding::preempt
        ), finishing);
    }

    /** @return residents a raid duty holds: a guard post, a ladder or a doorway, which a hold does not end */
    private Set<ActorId> onRaidDuty() {
        return union(union(this.guardPosts.activeActorIds(), this.ladderPrep.activeActorIds()), this.doorways.activeActorIds());
    }

    /** @return residents a crafting, smelting, building or plant-gathering step drives */
    /**
     * Who is at field work for a trade's purposes: farmers, foresters and keepers at field work
     * proper, and residents gathering berries or seed grass, may be taken from it, as a hold takes
     * them; the rest of those workers may not.
     */
    private VillagerInterruptibleWork tradeWork() {
        final Set<ActorId> gatherers = union(this.seeds.interruptibleActorIds(), this.berries.interruptibleActorIds());
        final Set<ActorId> open = union(union(union(this.farms.interruptibleActorIds(), this.forests.interruptibleActorIds()),
            this.herds.interruptibleActorIds()), gatherers);
        final Set<ActorId> closed = new HashSet<>(union(union(union(this.farms.activeActorIds(), this.forests.activeActorIds()),
            this.herds.activeActorIds()), union(this.seeds.activeActorIds(), this.berries.activeActorIds())));
        closed.removeAll(open);
        return new VillagerInterruptibleWork(open, closed, (actorId, tick) -> {
            this.preemptWork(actorId, tick);
            this.seeds.preempt(actorId, tick);
            this.berries.preempt(actorId, tick);
        });
    }

    /**
     * Who a repair may take from what it is doing (villagers were not repairing; live,
     * a village's only workers were at berries, in a talk or sheltering every time repair looked):
     * field workers at a safe point and gatherers, as for a trade, the two residents of an encounter
     * Villagers itself holds that is no trade's, and a buyer or seller on a trade walk whose deal is not
     * yet agreed. Anyone some other owner also has is left out, each asked by name: a consumer's hold
     * or request, a greeting or a wait at a goal, shelter, a meal, bed and the walk home, guard posts
     * and patrols, barricades and their drops, doorway clearing, a pickup, a chest trip, a hand-over, an
     * agreed trade, a craft or smelt, building, and the quarry.
     */
    private VillagerInterruptibleWork repairWork() {
        final VillagerInterruptibleWork field = this.tradeWork();
        final Set<ActorId> meeting = new HashSet<>();
        this.encounters.current().stream().filter(encounter -> encounter.cause() != ai.epic.villagers.api.VillagerEncounterCause.TRADE)
            .forEach(encounter -> {
                meeting.add(encounter.first().actorId());
                meeting.add(encounter.second().actorId());
            });
        final Set<ActorId> walking = new HashSet<>(this.neighbourTrades.activeActorIds());
        walking.removeAll(this.neighbourTrades.exchangingActorIds());
        final Set<ActorId> others = new HashSet<>();
        for (Set<ActorId> owned : List.of(
            this.upkeep.eatingActorIds(), this.episodes.actorIds(), this.rhythm.bedHeld(), this.rhythm.activeActorIds(),
            this.guardPosts.activeActorIds(), this.ladderPrep.activeActorIds(), this.doorways.activeActorIds(),
            this.shelter.activeActorIds(), this.gleaning.activeActorIds(), this.storehouse.activeActorIds(), this.gifts.activeActorIds(),
            this.neighbourTrades.exchangingActorIds(), this.crafting.activeActorIds(), this.smelting.activeActorIds(),
            this.guestBedCrafting.activeActorIds(), this.guestBeds.activeActorIds(), this.personalStorage.activeActorIds(),
            this.construction.activeActorIds(), this.farmBuilding.activeActorIds(), this.diggers(),
            this.requests.activeActorIds(), this.guards.activeActorIds(), field.uninterruptible()
        )) {
            others.addAll(owned);
        }
        // Every hold but an encounter's own: a consumer's talk, a greeting, a wait at a goal, a trade's encounter.
        this.engagements.activeActorIds().stream().filter(actorId -> !meeting.contains(actorId)).forEach(others::add);
        final Set<ActorId> open = new HashSet<>(union(union(field.interruptible(), meeting), walking));
        open.removeAll(others);
        return new VillagerInterruptibleWork(open, field.uninterruptible(), (actorId, tick) -> {
            field.leave().accept(actorId, tick);
            this.neighbourTrades.preempt(actorId, tick);
            // An encounter ends when one of its own holds is gone; the other resident goes on with its day.
            this.engagements.activeFor(actorId)
                .filter(hold -> hold.holder().equals(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY)
                    && VillagerResidentEncounters.REASON.equals(hold.reasonCode()))
                .ifPresent(hold -> this.engagements.end(hold.engagementId(), ai.epic.villagers.api.VillagerEngagementState.RELEASED));
        });
    }

    /** Residents a trade leaves alone: everyone an encounter would, less the workers a trade may take from field work. */
    private Set<ActorId> busyForTrades(final Set<ActorId> besides, final VillagerInterruptibleWork work) {
        // The sets that name a resident busy also name field workers and gatherers, whom work.interruptible()
        // judges instead; so every other owner that may have such a resident is asked by name.
        final Set<ActorId> others = new HashSet<>();
        for (Set<ActorId> owned : List.of(
            this.upkeep.eatingActorIds(), this.engagements.activeActorIds(), this.episodes.actorIds(), this.rhythm.bedHeld(),
            this.rhythm.activeActorIds(), this.guardPosts.activeActorIds(), this.ladderPrep.activeActorIds(), this.doorways.activeActorIds(),
            this.shelter.activeActorIds(), this.gleaning.activeActorIds(), this.storehouse.activeActorIds(), this.gifts.activeActorIds(),
            this.neighbourTrades.activeActorIds(), this.crafting.activeActorIds(), this.smelting.activeActorIds(),
            this.guestBedCrafting.activeActorIds(), this.guestBeds.activeActorIds(), this.personalStorage.activeActorIds(),
            this.construction.activeActorIds(), this.farmBuilding.activeActorIds(), this.diggers(),
            this.requests.activeActorIds(), this.guards.activeActorIds()
        )) {
            others.addAll(owned);
        }
        final Set<ActorId> busy = new HashSet<>(union(besides, this.busyForEncounters().keySet()));
        for (ActorId worker : work.interruptible()) {
            if (!others.contains(worker)) {
                busy.remove(worker);
            }
        }
        return busy;
    }

    /**
     * Every resident another owner drives, as far as is known before the harmful-ground step ticks: what this pass already
     * holds, every holder of the previous pass, and the owners that tick after it (villagers-review, 2026-11-15: a
     * patrolling guard or a stroller crossing a berry bush must not be given a walk over its own). Only the truly idle are
     * left.
     */
    private Set<ActorId> drivenBeforeHarmfulGround(final Set<ActorId> beforeWork) {
        final Set<ActorId> busy = new HashSet<>(beforeWork);
        this.lastHolders.forEach((owner, actors) -> {
            if (!"stepping out of a block that hurts it".equals(owner)) {
                busy.addAll(actors);
            }
        });
        for (Set<ActorId> active : List.of(this.driven, this.pitExit.activeActorIds(), this.leafEscape.activeActorIds(),
            this.requests.activeActorIds(), this.rhythm.activeActorIds(), this.rhythm.bedHeld(), this.guards.activeActorIds(),
            this.roam.activeActorIds(), this.leisure.activeActorIds(), this.traders.activeActorIds(), this.relocations.activeActorIds(), this.caveCobwebs.activeActorIds(),
            this.bedside.activeActorIds(), this.famineHunt.activeActorIds(), this.stringHunt.activeActorIds(), this.deadBushes.activeActorIds(),
            this.cobwebs.activeActorIds(), this.flowers.activeActorIds(), this.vines.activeActorIds(), this.logStripping.activeActorIds(),
            this.construction.activeActorIds(), this.farmBuilding.activeActorIds(),
            this.quarry.activeActorIds(), this.dirtPit.activeActorIds(), this.gardenTilling.activeActorIds(), this.working())) {
            busy.addAll(active);
        }
        return busy;
    }

    /**
     * The tools a resident holds for work that is not its role's, which no role keep covers: a stand-in miner's pickaxe
     * and a pit digger's shovel. They are reserved like a farmer's plot blocks, so no trade, hand-over or home chest
     * takes them (live 2026-11-29 on the test server: a miner who digs the dirt pit and a stand-in miner each paid with the tool).
     */
    private Set<ai.epic.core.api.inventory.ItemKey> secondJobTools(final ActorId actor) {
        final Set<ai.epic.core.api.inventory.ItemKey> tools = new HashSet<>(this.quarry.reservedTools(actor));
        tools.addAll(this.dirtPit.reservedTools(actor));
        return tools;
    }

    /** Residents a request or another Villagers owner drives, whom an encounter must leave alone, each with what drives it. */
    private Map<ActorId, String> busyForEncounters() {
        // A resident on its way out of a pit, leaves or off a perch has no chat: encounters run before those owners in a pass
        // (live 2026-11-23 on the test server: Pearl and Penelope, each digging a stair up out of a ravine, stopped to talk and
        // both stairs were cut short).
        final Set<ActorId> escaping = union(union(this.pitExit.activeActorIds(), this.leafEscape.activeActorIds()),
            union(this.perchExit.activeActorIds(), this.perchExit.perchedActorIds()));
        final Set<ActorId> busy = union(union(union(this.requests.activeActorIds(), this.driven), union(this.working(), this.guards.activeActorIds())),
            union(union(union(this.construction.activeActorIds(), this.farmBuilding.activeActorIds()), this.rhythm.bedHeld()), escaping));
        final Map<String, Set<ActorId>> owners = new java.util.LinkedHashMap<>();
        owners.put("a resident request", this.requests.activeActorIds());
        owners.putAll(this.lastHolders);
        owners.put("a patrol", this.guards.activeActorIds());
        owners.put("building", this.construction.activeActorIds());
        owners.put("farm building", this.farmBuilding.activeActorIds());
        owners.put("the quarry", this.quarry.activeActorIds());
        owners.put("the dirt pit", this.dirtPit.activeActorIds());
        owners.put("its walk out of a dirt pit", this.pitExit.activeActorIds());
        owners.put("breaking the leaves it stands in", this.leafEscape.activeActorIds());
        owners.put("its way down from a perch", union(this.perchExit.activeActorIds(), this.perchExit.perchedActorIds()));
        owners.put("tilling a garden", this.gardenTilling.activeActorIds());
        owners.put("its daily walk", this.rhythm.activeActorIds());
        owners.put("bed", this.rhythm.bedHeld());
        final Map<ActorId, String> named = new java.util.HashMap<>();
        for (ActorId actorId : busy) {
            named.put(actorId, owners.entrySet().stream().filter(owner -> owner.getValue().contains(actorId))
                .map(Map.Entry::getKey).findFirst().orElse("another task"));
        }
        return Map.copyOf(named);
    }

    /** Resolves the joined player and both original characters against loaded native bodies and current village duty. */
    private boolean hearsOriginalPair(final ai.epic.villagers.api.VillagerEncounter encounter, final java.util.UUID firstBody,
                                      final java.util.UUID secondBody, final java.util.UUID playerId) {
        final org.bukkit.entity.Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline() || player.isDead() || !this.capture.complete()
            || this.alert.alarmedVillages().contains(encounter.villageKey())) {
            return false;
        }
        final var bodies = java.util.Map.of(encounter.first(), firstBody, encounter.second(), secondBody);
        for (final var entry : bodies.entrySet()) {
            final var view = this.capture.byActor(entry.getKey().actorId()).orElse(null);
            if (view == null || !view.resident().identityId().equals(entry.getKey().identityId())
                || !view.villageKey().equals(encounter.villageKey()) || view.onDuty()
                || view.phase() != ai.epic.villagers.api.VillagerDailyPhase.ACTIVE
                || this.episodes.actorIds().contains(view.actorId())
                || VillagerResidentDirectory.providerEntityId(view.snapshot()).filter(entry.getValue()::equals).isEmpty()) {
                return false;
            }
            final var body = player.getWorld().getEntity(entry.getValue());
            if (body == null || !body.isValid() || body.isDead()
                || body.getLocation().distanceSquared(player.getLocation()) > HEARING_BLOCKS * HEARING_BLOCKS) {
                return false;
            }
        }
        return true;
    }

    /** Whether any player in the point's world is within {@link #HEARING_BLOCKS} of it, so residents' talk there is heard. */
    private boolean playerHears(final org.bukkit.Location point) {
        return point.getWorld() != null && point.getWorld().getPlayers().stream()
            .anyMatch(player -> player.getLocation().distanceSquared(point) <= HEARING_BLOCKS * HEARING_BLOCKS);
    }

    private boolean needsVillageHay(VillagerResidentView view) {
        return (this.crafting.wantsHay(view.actorId()) || this.herds.wantsHayFeed(view))
            && this.api.inventory().aggregateCounts(view.actorId()).value()
                .map(counts -> counts.getOrDefault(new ai.epic.core.api.inventory.ItemKey("minecraft:hay_block"),0)==0)
                .orElse(false);
    }

    private Set<ActorId> makers() {
        return union(this.makersBesides(this.berries), this.berries.activeActorIds());
    }

    /** Every maker but the given plant gathering, so a gatherer's own claim does not count it busy. */
    private Set<ActorId> makersBesides(final VillagerPlantGathering gathering) {
        return union(union(union(this.crafting.activeActorIds(), this.smelting.activeActorIds()),
                union(union(this.guestBedCrafting.activeActorIds(), this.guestBeds.activeActorIds()), this.personalStorage.activeActorIds())),
            union(union(this.construction.activeActorIds(), union(this.farmBuilding.activeActorIds(), this.gardenTilling.activeActorIds())),
                gathering == this.seeds ? this.berries.activeActorIds() : this.seeds.activeActorIds()));
    }

    /**
     * Residents whose work a player's request cannot interrupt. The walk home is interruptible while awake;
     * this filtering is confined to the request desk, leaving the host's busy snapshot intact for other owners.
     */
    /**
     * How many of exactly one item a village's read chests hold, for a farm plot's frame
     * ({@link VillagerFarmBuilding#frameCounts}): the item itself, never its storage group, and a chest not loaded
     * holds none of it.
     */
    static java.util.function.ToIntBiFunction<VillagerResidentCapture.Village, ai.epic.core.api.inventory.ItemKey> frameCounts(
        final VillagerChestReads chests
    ) {
        return (village, item) -> chests.count(village.key(), item);
    }

    /** Remove only this owner's synthetic field-work membership; every actual other owner retains its veto. */
    static Set<ActorId> personalStorageBusy(Map<String, Set<ActorId>> holders, Set<ActorId> privateOwned, Set<ActorId> actualOthers) {
        final Set<ActorId> busy = new HashSet<>(actualOthers);
        holders.forEach((owner, actors) -> {
            if ("field work".equals(owner)) actors.stream().filter(actor -> !privateOwned.contains(actor)).forEach(busy::add);
            else busy.addAll(actors);
        });
        return Set.copyOf(busy);
    }

    static Set<ActorId> busyForRequests(final Set<ActorId> driven, final Set<ActorId> walkingHome) {
        final Set<ActorId> busy = new HashSet<>(driven);
        busy.removeAll(walkingHome);
        return Set.copyOf(busy);
    }

    private static Set<String> unionKeys(final Set<String> first, final Set<String> second) {
        if (second.isEmpty()) {
            return first;
        }
        final Set<String> all = new HashSet<>(first);
        all.addAll(second);
        return all;
    }

    /** @return residents a quarry step, a mountain trip or a dirt pit step drives */
    private Set<ActorId> diggers() {
        return union(union(union(this.quarry.activeActorIds(), this.mountain.activeActorIds()), this.dirtPit.activeActorIds()),
            union(this.pitExit.activeActorIds(), this.leafEscape.activeActorIds()));
    }


    /** @return residents a farm, forest, herd or quarry session drives */
    private Set<ActorId> working() {
        return union(union(this.otherFieldWork(),this.mounts.activeActorIds()),this.saddling.activeActorIds());
    }

    /** Existing field workers, excluding the native mount owner when it checks other owners' claims. */
    private Set<ActorId> otherFieldWork(){return this.otherFieldWork(true);}
    private Set<ActorId> otherFieldWork(boolean forest) {
        // A cave trip counts as work, so that every other owner leaves its gatherer be until it is back.
        return union(this.personalStorage.activeActorIds(), this.fieldWorkBesidesPersonal(forest));
    }

    /** Current field owners without personal storage's own synthetic work reservation. */
    private Set<ActorId> fieldWorkBesidesPersonal(boolean forest) {
        return union(union(this.guestBedCrafting.activeActorIds(), this.guestBeds.activeActorIds()),
            union(union(union(this.farms.activeActorIds(), forest?this.forests.activeActorIds():Set.of()), this.herds.activeActorIds()),
                union(union(this.diggers(), this.fishing.activeActorIds()),
                    this.caveCobwebs == null ? Set.<ActorId>of() : this.caveCobwebs.activeActorIds())));
    }

    /** Every resident one of the named owners drives. */
    private static Set<ActorId> held(final java.util.Map<String, Set<ActorId>> holders) {
        final Set<ActorId> all = new HashSet<>();
        holders.values().forEach(all::addAll);
        return all;
    }

    private static Set<ActorId> union(final Set<ActorId> first, final Set<ActorId> second) {
        final Set<ActorId> union = new HashSet<>(first);
        union.addAll(second);
        return union;
    }

    /** Bounded read of one current resident's native-bedding prerequisite decisions; no action is submitted. */
    public List<String> beddingReport(final String name) {
        if (!Bukkit.isPrimaryThread()) { return List.of("Read bedding on the server thread."); }
        if (!this.dutyCapture.complete()) { return List.of("Bedding unavailable: resident_capture_incomplete"); }
        final var matching=this.dutyCapture.residents().stream().filter(view -> view.resident().identityName().equalsIgnoreCase(name)).toList();
        if (matching.size()!=1) { return List.of("Bedding needs one current resident named "+name+"; matches="+matching.size()); }
        final var view=matching.getFirst();
        final var lines=new java.util.ArrayList<>(this.guestBeds.report(view));

        lines.add(this.guestBedCrafting.proofReport(view.resident().identityId()));
        lines.add(this.rhythm.nightReport(view.actorId(), this.lastPassEnded));
        lines.add("recorded_holders_tick="+this.lastPassEnded+" holders="+this.lastHolders.entrySet().stream()
            .filter(entry -> entry.getValue().contains(view.actorId())).map(Map.Entry::getKey).sorted().limit(6).toList()
            +"; captured/last-check values are observations, not a new eligibility decision");
        return List.copyOf(lines);
    }

    /** Read-only original personal-container evidence; never triggers placement or a transfer. */
    public List<String> personalStorageReport(String name) {
        if (!Bukkit.isPrimaryThread()) return List.of("Read personal storage on the server thread.");
        if (!this.dutyCapture.complete()) return List.of("Personal storage unavailable: resident_capture_incomplete");
        final var matching=this.dutyCapture.residents().stream().filter(view -> view.resident().identityName().equalsIgnoreCase(name)).toList();
        if (matching.size()!=1) return List.of("Personal storage needs one current resident named "+name+"; matches="+matching.size());
        return this.personalStorage.report(matching.getFirst());
    }

    /** Sets or clears one resident's storage test wish ({@code VillagerPersonalStorage#testWish}); {@code arguments} is {@code storage <name> wish <item|clear> [count]}. */
    public List<String> personalStorageWish(String[] arguments) {
        if (!Bukkit.isPrimaryThread()) return List.of("Set a storage test wish on the server thread.");
        if (!this.dutyCapture.complete()) return List.of("Personal storage unavailable: resident_capture_incomplete");
        final var matching=this.dutyCapture.residents().stream().filter(view -> view.resident().identityName().equalsIgnoreCase(arguments[1])).toList();
        if (matching.size()!=1) return List.of("Personal storage needs one current resident named "+arguments[1]+"; matches="+matching.size());
        if ("clear".equalsIgnoreCase(arguments[3])) return this.personalStorage.testWish(matching.getFirst(), Optional.empty(), 0);
        try {
            return this.personalStorage.testWish(matching.getFirst(), Optional.of(new ai.epic.core.api.inventory.ItemKey(arguments[3])),
                arguments.length>4 ? Integer.parseInt(arguments[4]) : 1);
        } catch (IllegalArgumentException malformed) { return List.of("Storage test wish refused: give a namespaced item key and a whole count."); }
    }

    /** Bounded operator metadata and enclosure read on the server thread, with no planning or physical action. */
    public List<String> animalPensReport(final String name) {
        if (!Bukkit.isPrimaryThread()) { return List.of("Read animal pens on the server thread."); }
        if (!this.dutyCapture.complete()) { return List.of("Animal pens unavailable: resident_capture_incomplete"); }
        final var matching=this.dutyCapture.residents().stream().filter(view->view.resident().identityName().equalsIgnoreCase(name)).toList();
        if (matching.size()!=1) { return List.of("Animal pens need one current resident named "+name+"; matches="+matching.size()); }
        final List<String> lines=new java.util.ArrayList<>(this.construction.penReport(matching.getFirst().villageKey(),matching.getFirst().world()));
        lines.set(0,lines.getFirst()+" capture_tick="+this.dutyCapture.capturedTick()+"; enclosure reads loaded blocks only");
        return List.copyOf(lines);
    }

    /** Reads the current rest and order clocks for a server-console witness without running a work pass. */
    public List<String> craftOrderEvidence() {
        long tick = Bukkit.getCurrentTick();
        var result = new java.util.ArrayList<String>();
        result.add("craftorders tick=" + tick + " resting=" + this.rest.resting() + " idleSince=" + this.idleSince
            + " idleCredit=" + this.lastCraftIdleCredit + " wantsOpen=" + this.crafting.ordersTaken());
        result.addAll(this.crafting.orderEvidence(tick));
        return List.copyOf(result);
    }

    /** Reads an exact same-village craft decision from the latest complete duty capture. */
    public List<String> craftChoiceEvidence(String maker, String recipient, String item) {
        if (!Bukkit.isPrimaryThread() || !this.dutyCapture.complete()) return List.of("craftchoice capture_unavailable");
        var makers = this.dutyCapture.residents().stream().filter(view -> view.resident().identityName().equalsIgnoreCase(maker)).toList();
        var recipients = this.dutyCapture.residents().stream().filter(view -> view.resident().identityName().equalsIgnoreCase(recipient)).toList();
        if (makers.size() != 1 || recipients.size() != 1 || !makers.getFirst().villageKey().equals(recipients.getFirst().villageKey())) {
            return List.of("craftchoice requires two unique residents in the same village");
        }
        try {
            return this.crafting.choiceEvidence(makers.getFirst(), recipients.getFirst(),
                new ai.epic.core.api.inventory.ItemKey(item), this.dutyCapture, Bukkit.getCurrentTick());
        } catch (IllegalArgumentException invalidItem) {
            return List.of("craftchoice invalid item key");
        }
    }

    /** Explicit admin fixture invoking the production soil chooser on actual saved/live input. */
    public List<String> farmCropProof(final String name) {
        if (!Bukkit.isPrimaryThread()) { return List.of("Farm crop fixture requires server thread."); }
        if (!this.dutyCapture.complete()) { return List.of("Farm crop fixture blocked: resident_capture_incomplete"); }
        final var matching=this.dutyCapture.residents().stream().filter(view->view.resident().identityName().equalsIgnoreCase(name)).toList();
        if (matching.size()!=1) { return List.of("Farm crop fixture needs one current resident; matches="+matching.size()); }
        final var view=matching.getFirst();
        final var lines=new java.util.ArrayList<>(this.farmBuilding.cropProof(this.dutyCapture.villages().get(view.villageKey()),Bukkit.getCurrentTick()));
        lines.add("context_actor="+view.actorId()+" character="+view.resident().identityId()+" village="+view.villageKey()+"; context, not a forced worker");
        return List.copyOf(lines);
    }

    private VillagerTreeReplantPolicy.Decision replantAllowed(final VillagerTreeFellingIntent intent) {
        if(this.keepClear==null){return VillagerTreeReplantPolicy.Decision.UNKNOWN;}
        return VillagerTreeReplantPolicy.check(new VillagerTreeBasePolicy.Key(intent.topology().world(),intent.topology().worldKey(),intent.selected()),intent.replant(),this.keepClear.replantArea(intent.village()),this.treeGrowthClearance);
    }

    /** Bounded original-root/native-trip evidence only; no grant or navigation from the read. */
    public List<String> boatTravelReport(final String name) {
        if(!Bukkit.isPrimaryThread()){return List.of("Read boat travel on the server thread.");}
        if(!this.dutyCapture.complete()){return List.of("Boat travel unavailable: resident_capture_incomplete");}
        final var matching=this.dutyCapture.residents().stream().filter(view->view.resident().identityName().equalsIgnoreCase(name)).toList();
        if(matching.size()!=1){return List.of("Boat travel needs one current resident named "+name+"; matches="+matching.size());}
        final var lines=new java.util.ArrayList<>(this.boatTravel.report(matching.getFirst()));
        lines.add(this.carriedNavigation.report(matching.getFirst()));return List.copyOf(lines);
    }

    private Map<String, ai.epic.core.api.WorldPosition> naturalSpawnAreas() {
        final var areas = new java.util.HashMap<String, ai.epic.core.api.WorldPosition>();
        this.capture.villages().forEach((key, village) ->
            areas.put(key, ai.epic.villagers.core.VillagerWorldPositions.of(village.center())));
        return areas;
    }

    /** Bounded current Core epoch evidence; no control or heartbeat from the read. */
    public List<String> naturalSpawningReport(final String[] arguments) {
        if (!Bukkit.isPrimaryThread()) { return List.of("Read natural spawning on the server thread."); }
        if (arguments.length>2) { return List.of("Usage: /epicaivillagers spawning [page]"); }
        try { return this.naturalSpawning.report(arguments.length==2 ? Integer.parseInt(arguments[1]) : 1); }
        catch (NumberFormatException failure) { return List.of("Use an integer spawning page."); }
    }

    /** Bounded read-only code-price/quote preflight; no consent, request or inventory mutation. */
    public List<String> tradeLotsReport(final String[] arguments) {
        final boolean carried = arguments.length > 0 && "carriedlot".equalsIgnoreCase(arguments[0]);
        final String title = carried ? "Carried lots" : "Store lots";
        if (!Bukkit.isPrimaryThread()) { return List.of("Read trade lots on the server thread."); }
        if (arguments.length<3 || arguments.length>4) { return List.of("Usage: /epicaivillagers "+(carried ? "carriedlot" : "storelot")+" <resident> <online buyer UUID> [item_key]"); }
        final var sellers = this.reconciler.interactions(this.dutyCapture);
        if (!sellers.complete()) { return List.of(title+" unavailable: resident_capture_incomplete"); }
        final var matching=sellers.residents().stream().filter(view->view.resident().identityName().equalsIgnoreCase(arguments[1])).toList();
        if (matching.size()!=1) { return List.of(title+" need one current resident named "+arguments[1]+"; matches="+matching.size()); }
        if (arguments.length==4 && (arguments[3].length()>128 || !arguments[3].matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))) {
            return List.of("Use a namespaced item key.");
        }
        try {
            return new VillagerTradeLots(this.requests,this.storeStock).report(matching.getFirst(),java.util.UUID.fromString(arguments[2]),
                sellers,arguments.length==4 ? java.util.Optional.of(new ai.epic.core.api.inventory.ItemKey(arguments[3])) : java.util.Optional.empty(),carried);
        } catch (IllegalArgumentException failure) { return List.of("Use a current online buyer UUID and valid item key."); }
    }

    /** Bounded current chest facts for one named item; no quote, control or inventory mutation. */
    public List<String> storeReport(final String[] arguments) {
        if (!Bukkit.isPrimaryThread()) { return List.of("Read village storage on the server thread."); }
        if (arguments.length<3 || arguments.length>4) { return List.of("Usage: /epicaivillagers store <resident> <item_key> [page]"); }
        if (!this.dutyCapture.complete()) { return List.of("Store unavailable: resident_capture_incomplete"); }
        final var matching=this.dutyCapture.residents().stream().filter(view->view.resident().identityName().equalsIgnoreCase(arguments[1])).toList();
        if (matching.size()!=1) { return List.of("Store needs one current resident named "+arguments[1]+"; matches="+matching.size()); }
        if (arguments[2].length()>128 || !arguments[2].matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) { return List.of("Use a namespaced item key."); }
        try {
            return this.storeStock.report(matching.getFirst(),new ai.epic.core.api.inventory.ItemKey(arguments[2]),
                arguments.length==4 ? Integer.parseInt(arguments[3]) : 1,this.dutyCapture.capturedTick());
        } catch (IllegalArgumentException failure) { return List.of("Use an integer store page and a valid item key."); }
    }

    /** Operator-only historical receipt plan/apply; reads and the atomic write run on the command's server thread. */
    public List<String> reconcileLoad(final String[] arguments) {
        final List<String> result = this.loadReconciliation.command(arguments);
        if (arguments.length == 5 && "apply".equalsIgnoreCase(arguments[4])) {
            result.forEach(this.activity::info);
        }
        return result;
    }


    /**
     * Whether the house holding a bed is open to the outside, with blocks its village's plan recorded gone and no closed
     * room in Core's survey holding the bed. No survey yet, as just after a restart, counts as open: live 2026-12-01 on
     * the test server Elena was brought to an open house 70 s after a restart, before Core's survey, and a zombie killed her there.
     */
    /** How long a bed's open-house answer is kept, in server ticks: the daily rhythm asked it for every resident on every pass. */
    static final long OPEN_HOUSE_KEPT_TICKS = 100L;
    private record KeptOpenHouse(long tick, boolean open) { }
    private final Map<String, KeptOpenHouse> keptOpenHouses = new java.util.HashMap<>();

    /**
     * Whether the house of the bed at x, y, z is open, kept for {@link #OPEN_HOUSE_KEPT_TICKS}: each answer reads every
     * recorded block of the village's houses, and Core's server-thread recording of the test server (2026-12-04) put these reads,
     * asked for every resident on every rhythm pass, at 6.6% of the tick.
     */
    private boolean openHouse(final String village, final int x, final int y, final int z) {
        final long tick = this.capture.capturedTick();
        final String key = village + "|" + x + "," + y + "," + z;
        final KeptOpenHouse kept = this.keptOpenHouses.get(key);
        if (kept != null && tick >= kept.tick() && tick < kept.tick() + OPEN_HOUSE_KEPT_TICKS) {
            return kept.open();
        }
        final boolean open = this.openHouseNow(village, x, y, z);
        if (this.keptOpenHouses.size() > 4096) this.keptOpenHouses.clear();
        this.keptOpenHouses.put(key, new KeptOpenHouse(tick, open));
        return open;
    }

    private boolean openHouseNow(final String village, final int x, final int y, final int z) {
        final VillagerResidentCapture.Village observed = this.capture.villages().get(village);
        if (observed == null || this.gatherBuildings.surveyed(village).stream()
            .anyMatch(building -> VillagerDoorBarricade.holds(building, x, y, z))) {
            return false;
        }
        return this.construction.villagePlans().houseMisses(observed, x, y, z);
    }

    /** How far from a village's centre a flower or vine must stand to be gathered: beyond its houses and gardens. */
    private static final int VILLAGE_PLANTS_KEPT_BLOCKS = 32;

    /** Whether one of a resident's wishes waits on an item of these block keys, such as a crafter's flowers for a dye. */
    private boolean waitsOn(final ActorId actorId, final Set<String> items) {
        return this.wishlists.wishes(actorId).value().orElse(List.of()).stream()
            .anyMatch(wish -> wish.accepted().stream().anyMatch(item -> items.contains(item.value())));
    }
}
