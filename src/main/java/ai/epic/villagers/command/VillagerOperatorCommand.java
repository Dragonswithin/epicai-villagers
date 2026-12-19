package ai.epic.villagers.command;

import java.util.function.Function;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.defence.VillagerVillageDefence;
import ai.epic.villagers.population.VillagerBedBlocks;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/**
 * Operator and player surface of {@code /epicaivillagers}: inspecting Villagers-owned residents,
 * recovering death replacements, and each player's choice to see residents' labels. The console-only
 *
 * <p>{@code status} lists pending replacement debts, {@code residents} lists the roster with
 * each body's entity UUID, state, position, and label as Core reports them
 * ({@link VillagerResidentLines}),
 * {@code run} forces one replacement attempt, {@code recover} queues a replacement for a
 * death Villagers did not observe, such as one while it was not running, and {@code park} and
 * {@code unpark} take every resident out of Core and put the same characters back
 * ({@link VillagerResidentParking}), for a Core measurement that needs an empty registry, and
 * {@code melee <actor id prefix> on|off} limits one resident to swords for a live test (the stuck
 * chase: a guard must pursue a target it cannot shoot), or gives its weapons back, and
 * {@code kit <actor id prefix>} stocks one resident with a guard's raid kit for a live test, and
 * {@code unkit <actor id prefix> <x> <y> <z>} takes it back, a supply at a time into that chest
 * ({@link VillagerRaidKit}), and {@code supply <actor id prefix> <item_key> <amount>} stages one fixture supply for a
 * live test without touching what the resident wears;
 * {@code hostility list|pardon <player>} shows and clears the players villages hold hostile
 * ({@link VillagerHostilityCommand}), and {@code wishes <name>} lists what a resident wants and
 * needs and does not carry ({@code VillagerResidentService.wishlist}) and what it carries, item by item, and {@code walls} each
 * village's planned wall ({@code VillagerWallPlans}), and {@code plan} each village's recorded plan,
 * which pieces it keeps up and what it misses ({@code VillagerVillagePlans}), and
 * {@code meet <resident> <resident>} starts an encounter at once between two free residents of one
 * village standing near each other, named or by actor id prefix ({@code VillagerResidentEncounters#meet}),
 * for a live proof of village talk, saying what keeps a resident that is not free, and
 * {@code meet near [within <seconds>]}, for a player, the two free residents nearest it, looking
 * until the time is up and answering once ({@code VillagerResidentEncounters#meetNear}), and
 * {@code trade near}, for a player, sets up one trade between two free residents near it who agree
 * on a price ({@code VillagerNeighbourTrades#tradeNear}), or says which condition no pair meets, and
 * {@code trade buyer} gives only a buyer bread, for a sale by a seller already there, and
 * {@code trade stage} first gives the two free residents of one village nearest the player what a
 * trade needs (oak logs to one, bread to the other, {@code VillagerNeighbourTrades#tradeStage}), for a
 * live proof of residents' bargaining, and
 * {@code trader}, for a player, lists the travelling traders' trips; {@code trader send [village key]}
 * sends the trader of the village it stands in or names at once, {@code trader plan [village key]} says
 * where that trader would go now and what the host lacks that home can serve, sending nobody
 * ({@code VillagerTravellingTraders#prospect}), and {@code trader send-as <name>}
 * sends a named resident as a stand-in for a live proof ({@code VillagerTravellingTraders#send}); and
 * {@code guards [x y z]}, for a player, lists the guards of the village it stands in and every place
 * they may be sent, with what stands there and, when a point is named, how far each is from it
 * ({@code VillagerOperatorLevers#guards}), and
 * {@code barricades [x y z]}, for a player, says what the look for barricades left standing reads in
 * the village it stands in ({@code VillagerDoorBarricade#describe}), and
 * {@code quote <resident> refuse-next [times]} makes that resident's next public trade quote refuse with counter-terms,
 * for a live test of a consumer's refused bill ({@code VillagerQuoteRefusalLever}), and
 * {@code forget <village key>} previews, and with the previewed fingerprint carries out, the forgetting of one
 * village: its beds take no resident again and its residents travel to the nearest other village as its guests, or
 * are removed where there is none ({@code VillagerForgottenVillages}, {@code VillagerRelocations}); {@code forget list}
 * shows the forgotten villages and the residents still travelling, {@code forget restore <village key>} lifts the bar, and
 * {@code description <village key>} reads crafting roles and unavailable goods from the village API;
 * {@code activity-log [on|off]} shows or switches the residents' activity lines in the console
 * ({@code VillagerActivityLogger}) until the next start; these need
 * {@value #PERMISSION}. {@code labels on|off} records whether the calling player sees
 * residents' overhead labels (needs {@value #LABEL_PERMISSION}, granted to everyone by default)
 * and works only when the operator turned per-player labels on; the preference is stored in
 * {@link VillagerLabelPreferences} and the labels are rewritten on the next passes. Core's labels
 * can only be hidden whole, so the former name-only and profession-only modes are not
 * offered.</p>
 */
public final class VillagerOperatorCommand implements CommandExecutor, TabCompleter {
    private static final String PERMISSION = "epicai.villagers.replacements";
    private static final String LABEL_PERMISSION = "epicai.villagers.labels";
    /** Longest {@code meet near within} wait, matching {@code VillagerResidentEncounters.MAX_NEAR_WAIT_TICKS}. */
    private static final int MAX_MEET_WAIT_SECONDS = 300;
    private final java.util.function.BiFunction<String, Boolean, Optional<String>> meleeOnly;
    private Function<String, List<String>> encounterStatus = id -> List.of("The Villagers runtime is not running.");
    private final java.util.function.BinaryOperator<String> meet;
    private final java.util.function.BiConsumer<Player, Integer> meetNear;
    private final java.util.function.BiFunction<Player, Boolean, String> tradeNear;
    private Function<String, String> villageDescription = key -> "Village descriptions are unavailable.";
    private Function<String[],List<String>> villageDump = args -> List.of("Village record snapshots are unavailable.");
    private Function<String[],List<String>> villageForget = args -> List.of("Village forgetting is unavailable.");
    private Function<String,List<String>> personalStorageReport = name -> List.of("The Villagers runtime is not running.");
    private Function<String[],List<String>> personalStorageWish = arguments -> List.of("The Villagers runtime is not running.");
    private Function<String[],List<String>> quoteLever = arguments -> List.of("The quote test lever is unavailable.");
    private Function<String,List<String>> beddingReport = name -> List.of("The Villagers runtime is not running.");
    private Function<String,List<String>> farmCropProof = name -> List.of("The Villagers runtime is not running.");
    private Function<String,List<String>> boatReport = name -> List.of("The Villagers runtime is not running.");
    private Function<String,List<String>> penReport = name -> List.of("The Villagers runtime is not running.");
    private Function<String[],List<String>> storeReport = arguments -> List.of("The Villagers runtime is not running.");
    private Function<String[],List<String>> naturalSpawningReport=arguments->List.of("The Villagers runtime is not running.");
    private Function<String[],List<String>> tradeLotsReport=arguments->List.of("The Villagers runtime is not running.");
    private Function<String[], List<String>> reconcileLoad = arguments -> List.of("The Villagers runtime is not running.");
    private Function<Player, String> tradeBuyer = player -> "The Villagers runtime is not running.";
    private final java.util.function.BiFunction<Player, int[], List<String>> barricades;
    private final java.util.function.BiFunction<Player, int[], List<String>> guards;
    private final java.util.function.BiFunction<Player, String[], List<String>> trader;
    private final VillagerReplacementCoordinator replacements;
    private final VillagerResidentRoster roster;
    private final VillagerLabelPreferences labels;
    private final boolean perPlayerLabels;
    private final Runnable labelsChanged;
    private final VillagerResidentLines residentLines;
    private final VillagerRaidKit raidKit;
    private final VillagerResidentParking parking;
    private final Supplier<List<ActorSpawnRequestId>> stopEverything;
    private final VillagerHostilityCommand hostility;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishlists;
    /** Core inventory, for what a resident carries in the wishes lines. */
    private final ai.epic.core.api.inventory.InventoryService inventory;
    private final Supplier<Map<String, String>> walls;
    private final Supplier<List<String>> plans;
    private final ai.epic.villagers.runtime.VillagerActivityLogger activity;

    /**
     * Creates the command.
     *
     * @param replacements death-replacement coordinator
     * @param roster durable resident roster
     * @param labels players who hid residents' labels
     * @param perPlayerLabels whether the operator turned per-player labels on
     * @param labelsChanged told after a player's preference changed
     * @param actors Core actor service, for each resident's body
     * @param mannequins Core mannequin service, for each resident's label
     * @param inventory Core inventory, to read and deposit a staged kit's supplies
     * @param parking takes residents out of Core and puts them back
     * @param stopEverything stops every behavior before a park and returns the provisions Core
     *     still runs for Villagers
     * @param defence the players villages hold hostile
     * @param wishlists each resident's wishlist
     * @param walls each village's wall plan, described
     * @param plans each village's recorded plan, described line by line
     * @param meleeOnly limits a resident to swords, or gives its weapons back
     * @param meet starts an encounter between two named residents and says what happened
     * @param meetNear starts one between the two free residents nearest a player, looking for the
     *     given seconds, and tells the player once
     * @param trader lists the travelling traders' trips, or sends the trader of the village a player stands in or names
     * @param guards says where the guards of the village a player stands in are and may be sent
     * @param barricades says what the look for barricades left standing reads in the village a player stands in
     * @param tradeNear sets up one trade between two free residents near a player, or with {@code true} stages one first, and says what happened
     * @param activity the residents' activity log, which {@code activity-log on|off} switches
     */
    public VillagerOperatorCommand(
        final VillagerReplacementCoordinator replacements,
        final VillagerResidentRoster roster,
        final VillagerLabelPreferences labels,
        final boolean perPlayerLabels,
        final Runnable labelsChanged,
        final ActorService actors,
        final MannequinService mannequins,
        final ai.epic.core.api.inventory.InventoryService inventory,
        final VillagerResidentParking parking,
        final Supplier<List<ActorSpawnRequestId>> stopEverything,
        final VillagerVillageDefence defence,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishlists,
        final Supplier<Map<String, String>> walls,
        final Supplier<List<String>> plans,
        final java.util.function.BiFunction<String, Boolean, Optional<String>> meleeOnly,
        final java.util.function.BinaryOperator<String> meet,
        final java.util.function.BiConsumer<Player, Integer> meetNear,
        final java.util.function.BiFunction<Player, Boolean, String> tradeNear,
        final java.util.function.BiFunction<Player, int[], List<String>> barricades,
        final java.util.function.BiFunction<Player, int[], List<String>> guards,
        final java.util.function.BiFunction<Player, String[], List<String>> trader,
        final ai.epic.villagers.runtime.VillagerActivityLogger activity
    ) {
        this.meleeOnly = java.util.Objects.requireNonNull(meleeOnly, "meleeOnly");
        this.meet = java.util.Objects.requireNonNull(meet, "meet");
        this.meetNear = java.util.Objects.requireNonNull(meetNear, "meetNear");
        this.tradeNear = java.util.Objects.requireNonNull(tradeNear, "tradeNear");
        this.barricades = java.util.Objects.requireNonNull(barricades, "barricades");
        this.guards = java.util.Objects.requireNonNull(guards, "guards");
        this.trader = java.util.Objects.requireNonNull(trader, "trader");
        this.replacements = java.util.Objects.requireNonNull(replacements, "replacements");
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
        this.labels = java.util.Objects.requireNonNull(labels, "labels");
        this.perPlayerLabels = perPlayerLabels;
        this.labelsChanged = java.util.Objects.requireNonNull(labelsChanged, "labelsChanged");
        this.residentLines = new VillagerResidentLines(actors, mannequins);
        this.raidKit = new VillagerRaidKit(mannequins, inventory, roster);
        this.inventory = java.util.Objects.requireNonNull(inventory, "inventory");
        this.parking = java.util.Objects.requireNonNull(parking, "parking");
        this.stopEverything = java.util.Objects.requireNonNull(stopEverything, "stopEverything");
        this.hostility = new VillagerHostilityCommand(defence);
        this.wishlists = java.util.Objects.requireNonNull(wishlists, "wishlists");
        this.walls = java.util.Objects.requireNonNull(walls, "walls");
        this.plans = java.util.Objects.requireNonNull(plans, "plans");
        this.activity = java.util.Objects.requireNonNull(activity, "activity");
    }

    /**
     * Sets what {@code trade buyer} does: gives the free resident nearest a player that wishes for
     * door blocks bread to pay with, and no neighbour any logs, for a sale by a seller already there.
     *
     * @param tradeBuyer stocks the buyer and says what it did
     */
    public void tradeBuyer(final Function<Player, String> tradeBuyer) {
        this.tradeBuyer = java.util.Objects.requireNonNull(tradeBuyer, "tradeBuyer");
    }

    /**
     * Tells the {@code residents} list each resident's village.
     *
     * @param village a resident's village key, with its name in brackets once it has one
     */
    public void residentVillages(final java.util.function.Function<ai.epic.villagers.population.VillagerResident, String> village) {
        this.residentLines.villages(village);
    }

    /** Installs the owner-owned historical LOAD receipt validator. */
    public void reconcileLoad(final Function<String[], List<String>> reconcileLoad) {
        this.reconcileLoad = java.util.Objects.requireNonNull(reconcileLoad, "reconcileLoad");
    }

    /** Binds the synchronous crafting summary from the public village service. */
    public void villageDescription(final Function<String, String> reader) {
        this.villageDescription = java.util.Objects.requireNonNull(reader, "reader");
    }

    /** Installs the exact read-only village-state snapshot, without a reset/forget action. */
    public void villageDump(final Function<String[],List<String>> dump) {this.villageDump=java.util.Objects.requireNonNull(dump,"dump");}

    /** Installs the test lever {@code quote <name> refuse-next [times]} and {@code quote <name> clear} ({@code VillagerQuoteRefusalLever}). */
    public void quoteLever(final Function<String[],List<String>> lever) {this.quoteLever=java.util.Objects.requireNonNull(lever,"lever");}

    /** Installs the test lever {@code storage <name> wish <item_key> [count]} and {@code wish clear} ({@code VillagerPersonalStorage#testWish}). */
    public void personalStorageWish(final Function<String[],List<String>> wish) {this.personalStorageWish=java.util.Objects.requireNonNull(wish,"wish");}

    /**
     * Installs {@code forget <village key>} (preview), {@code forget <village key> <fingerprint>} (do it),
     * {@code forget list} and {@code forget restore <village key>}
     * ({@code ai.epic.villagers.population.VillagerForgottenVillages}).
     */
    public void villageForget(final Function<String[],List<String>> forget) {this.villageForget=java.util.Objects.requireNonNull(forget,"forget");}

    /** Installs the read-only personal home-container evidence report. */
    public void personalStorageReport(Function<String,List<String>> reader) { this.personalStorageReport=java.util.Objects.requireNonNull(reader); }

    /** Installs the bounded native-bedding prerequisite reader. */
    public void beddingReport(final Function<String,List<String>> reader) { this.beddingReport=java.util.Objects.requireNonNull(reader,"reader"); }
    public void farmCropProof(final Function<String,List<String>> fixture) { this.farmCropProof=java.util.Objects.requireNonNull(fixture,"fixture"); }

    /** Composition only: read-only current grant/physical trip evidence. */
    public void boatReport(final Function<String,List<String>> reader) { this.boatReport=java.util.Objects.requireNonNull(reader,"reader"); }
    public void penReport(final Function<String,List<String>> reader) { this.penReport=java.util.Objects.requireNonNull(reader,"reader"); }

    /** Composition only: bounded, read-only storage facts behind the operator permission. */
    public void storeReport(final Function<String[],List<String>> reader) { this.storeReport=java.util.Objects.requireNonNull(reader,"reader"); }

    /** Composition only: Core epoch/status evidence behind the operator permission. */
    public void naturalSpawningReport(final Function<String[],List<String>> reader) { this.naturalSpawningReport=java.util.Objects.requireNonNull(reader,"reader"); }

    /** Composition only: current full-price-lot facts behind the operator permission. */
    public void tradeLotsReport(final Function<String[],List<String>> reader) { this.tradeLotsReport=java.util.Objects.requireNonNull(reader,"reader"); }

    /** {@inheritDoc} */
    @Override
    public boolean onCommand(
        final CommandSender sender,
        final Command command,
        final String label,
        final String[] arguments
    ) {
        if (arguments.length > 0 && "labels".equalsIgnoreCase(arguments[0])) {
            return this.labels(sender, label, arguments);
        }
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage("You do not have permission to manage village residents.");
            return true;
        }
        if (arguments.length > 0 && "description".equalsIgnoreCase(arguments[0])) {
            sender.sendMessage(arguments.length == 2 ? this.villageDescription.apply(arguments[1])
                : "Usage: /" + label + " description <exact village key>");
            return true;
        }
        if(arguments.length>0&&"dump".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2?this.villageDump.apply(arguments):List.of("Usage: /"+label+" dump <exact saved village key>"))
                .forEach(sender::sendMessage);return true;
        }
        if(arguments.length>0&&"forget".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2||arguments.length==3?this.villageForget.apply(arguments)
                :List.of("Usage: /"+label+" forget <exact saved village key> [fingerprint] | forget list | forget restore <village key>"))
                .forEach(sender::sendMessage);return true;
        }
        if (arguments.length > 0 && "quote".equalsIgnoreCase(arguments[0])) {
            ((arguments.length == 3 || arguments.length == 4) && ("refuse-next".equalsIgnoreCase(arguments[2]) || "clear".equalsIgnoreCase(arguments[2]))
                ? this.quoteLever.apply(arguments) : List.of("Usage: /"+label+" quote <resident name> refuse-next [times] | quote <resident name> clear"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length > 0 && "storage".equalsIgnoreCase(arguments[0])) {
            (arguments.length == 2 ? this.personalStorageReport.apply(arguments[1])
                : (arguments.length == 4 || arguments.length == 5) && "wish".equalsIgnoreCase(arguments[2]) ? this.personalStorageWish.apply(arguments)
                : List.of("Usage: /"+label+" storage <resident name> [wish <item_key> [count] | wish clear]"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length > 0 && "bedding".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2 ? this.beddingReport.apply(arguments[1]) : List.of("Usage: /"+label+" bedding <resident name>"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && "farmproof".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2 ? this.farmCropProof.apply(arguments[1]) : List.of("Usage: epicaivillagers farmproof <resident>"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && "boats".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2 ? this.boatReport.apply(arguments[1]) : List.of("Usage: /"+label+" boats <resident name>"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && "pens".equalsIgnoreCase(arguments[0])) {
            (arguments.length==2 ? this.penReport.apply(arguments[1]) : List.of("Usage: /"+label+" pens <resident name>"))
                .forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && "store".equalsIgnoreCase(arguments[0])) {
            this.storeReport.apply(arguments).forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && "spawning".equalsIgnoreCase(arguments[0])) {
            this.naturalSpawningReport.apply(arguments).forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length>0 && ("storelot".equalsIgnoreCase(arguments[0]) || "carriedlot".equalsIgnoreCase(arguments[0]))) {
            this.tradeLotsReport.apply(arguments).forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length > 0 && "reconcile-load".equalsIgnoreCase(arguments[0])) {
            this.reconcileLoad.apply(arguments).forEach(sender::sendMessage);
            return true;
        }
        if (arguments.length == 0 || "status".equalsIgnoreCase(arguments[0])) {
            return this.status(sender);
        }
        if ("residents".equalsIgnoreCase(arguments[0])) {
            return this.residents(sender);
        }
        if ("run".equalsIgnoreCase(arguments[0])) {
            return this.runOne(sender);
        }
        if ("recover".equalsIgnoreCase(arguments[0])) {
            return this.recover(sender, label, arguments);
        }
        if ("melee".equalsIgnoreCase(arguments[0])) {
            return this.melee(sender, arguments);
        }
        if ("meet".equalsIgnoreCase(arguments[0])) {
            return this.meet(sender, label, arguments);
        }
        if ("trade".equalsIgnoreCase(arguments[0])) {
            final boolean stage = arguments.length == 2 && "stage".equalsIgnoreCase(arguments[1]);
            if (arguments.length == 2 && "buyer".equalsIgnoreCase(arguments[1])) {
                sender.sendMessage(sender instanceof Player player ? this.tradeBuyer.apply(player) : "Only a player can ask for the residents near it.");
                return true;
            }
            sender.sendMessage(arguments.length != 2 || !stage && !"near".equalsIgnoreCase(arguments[1])
                ? "Usage: /" + label + " trade <near|stage|buyer>"
                : sender instanceof Player player ? this.tradeNear.apply(player, stage) : "Only a player can ask for the residents near it.");
            return true;
        }
        if ("trader".equalsIgnoreCase(arguments[0])) {
            final boolean list = arguments.length == 1;
            final boolean send = arguments.length >= 2 && arguments.length <= 3
                && ("send".equalsIgnoreCase(arguments[1]) || "plan".equalsIgnoreCase(arguments[1]));
            final boolean sendAs = arguments.length == 3 && "send-as".equalsIgnoreCase(arguments[1]);
            if (!(sender instanceof Player player) || !list && !send && !sendAs) {
                sender.sendMessage(sender instanceof Player ? "Usage: /" + label + " trader [plan [village key] | send [village key] | send-as <resident name>]"
                    : "Only a player can ask for the village it stands in.");
                return true;
            }
            this.trader.apply(player, arguments).forEach(sender::sendMessage);
            return true;
        }
        if ("guards".equalsIgnoreCase(arguments[0])) {
            final boolean point = arguments.length == 4 && java.util.stream.Stream.of(arguments).skip(1).allMatch(part -> part.matches("-?\\d+"));
            if (!(sender instanceof Player player) || arguments.length != 1 && !point) {
                sender.sendMessage(sender instanceof Player ? "Usage: /" + label + " guards [x y z]" : "Only a player can ask for the village it stands in.");
                return true;
            }
            this.guards.apply(player, point
                ? new int[] {Integer.parseInt(arguments[1]), Integer.parseInt(arguments[2]), Integer.parseInt(arguments[3])} : null)
                .forEach(sender::sendMessage);
            return true;
        }
        if ("barricades".equalsIgnoreCase(arguments[0])) {
            final boolean cell = arguments.length == 4 && java.util.stream.Stream.of(arguments).skip(1).allMatch(part -> part.matches("-?\\d+"));
            if (!(sender instanceof Player player) || arguments.length != 1 && !cell) {
                sender.sendMessage(sender instanceof Player ? "Usage: /" + label + " barricades [x y z]" : "Only a player can ask for the village it stands in.");
                return true;
            }
            this.barricades.apply(player, cell
                ? new int[] {Integer.parseInt(arguments[1]), Integer.parseInt(arguments[2]), Integer.parseInt(arguments[3])} : null)
                .forEach(sender::sendMessage);
            return true;
        }
        if ("unkit".equalsIgnoreCase(arguments[0])) {
            sender.sendMessage(arguments.length == 5 && java.util.stream.Stream.of(arguments).skip(2).allMatch(part -> part.matches("-?\\d+"))
                ? this.raidKit.unstock(arguments[1], Integer.parseInt(arguments[2]), Integer.parseInt(arguments[3]), Integer.parseInt(arguments[4]))
                : "Usage: /villagers unkit <actor id prefix> <chest x> <chest y> <chest z>");
            return true;
        }
        if ("supply".equalsIgnoreCase(arguments[0])) {
            try {
                sender.sendMessage(arguments.length == 4 ? this.raidKit.supply(arguments[1], arguments[2], Integer.parseInt(arguments[3]))
                    : "Usage: /" + label + " supply <actor id prefix> <item_key> <amount>");
            } catch (NumberFormatException malformed) {
                sender.sendMessage("Usage: /" + label + " supply <actor id prefix> <item_key> <amount>");
            }
            return true;
        }
        if ("kit".equalsIgnoreCase(arguments[0])) {
            sender.sendMessage(arguments.length == 2
                ? this.raidKit.stock(arguments[1])
                : "Usage: /villagers kit <actor id prefix>");
            return true;
        }
        if ("park".equalsIgnoreCase(arguments[0])) {
            if (arguments.length == 1) return this.park(sender);
            if (arguments.length == 2 && "status".equalsIgnoreCase(arguments[1])) {
                this.parking.inventoryStatus().forEach(sender::sendMessage);
            } else {
                sender.sendMessage("Usage: /" + label + " park [status]");
            }
            return true;
        }
        if ("unpark".equalsIgnoreCase(arguments[0])) {
            return this.unpark(sender);
        }
        if ("hostility".equalsIgnoreCase(arguments[0])) {
            return this.hostility.handle(sender, label, arguments);
        }
        if ("wishes".equalsIgnoreCase(arguments[0])) {
            return this.wishes(sender, label, arguments);
        }
        if ("walls".equalsIgnoreCase(arguments[0])) {
            final Map<String, String> planned = this.walls.get();
            sender.sendMessage("Village walls planned: " + planned.size());
            planned.forEach((village, summary) -> sender.sendMessage("- " + village + ": " + summary));
            return true;
        }
        if ("activity-log".equalsIgnoreCase(arguments[0])) {
            if (arguments.length == 2 && List.of("on", "off").contains(arguments[1].toLowerCase(Locale.ROOT))) {
                this.activity.setEnabled("on".equalsIgnoreCase(arguments[1]));
            } else if (arguments.length != 1) {
                sender.sendMessage("Usage: /villagers activity-log [on|off]");
                return true;
            }
            sender.sendMessage("Residents' activity log: " + (this.activity.enabled() ? "on" : "off")
                + " (kept across restarts; logging.activity in config.yml sets it only until an operator first chooses).");
            return true;
        }
        if ("plan".equalsIgnoreCase(arguments[0])) {
            final List<String> lines = this.plans.get();
            sender.sendMessage("Village plans: " + lines.stream().filter(line -> !line.startsWith(" ")).count());
            lines.forEach(line -> sender.sendMessage(line.startsWith(" ") ? line : "- " + line));
            return true;
        }
        sender.sendMessage(usage(label));
        return true;
    }

    /** Supplies a server-thread read of the original pair, hold identities, and guest count. */
    public void encounterStatus(final Function<String, List<String>> reader) {
        this.encounterStatus = java.util.Objects.requireNonNull(reader, "reader");
    }

    /** Starts an encounter between two named residents, or the two free residents nearest the calling player. */
    private boolean meet(final CommandSender sender, final String label, final String[] arguments) {
        if (arguments.length >= 2 && "status".equalsIgnoreCase(arguments[1])) {
            if (arguments.length > 3) {
                sender.sendMessage("Usage: /" + label + " meet status [encounter UUID]");
            } else {
                this.encounterStatus.apply(arguments.length == 3 ? arguments[2] : "").forEach(sender::sendMessage);
            }
            return true;
        }
        final boolean near = arguments.length >= 2 && "near".equalsIgnoreCase(arguments[1]);
        if (near && (arguments.length == 2 || arguments.length == 4 && "within".equalsIgnoreCase(arguments[2])
            && arguments[3].matches("\\d{1,3}") && Integer.parseInt(arguments[3]) <= MAX_MEET_WAIT_SECONDS)) {
            if (sender instanceof Player player) {
                this.meetNear.accept(player, arguments.length == 4 ? Integer.parseInt(arguments[3]) : 0);
            } else {
                sender.sendMessage("Only a player can ask for the residents near it; name two residents instead.");
            }
            return true;
        }
        sender.sendMessage(arguments.length == 3 && !near
            ? this.meet.apply(arguments[1], arguments[2])
            : "Usage: /" + label + " meet <resident> <resident> | meet near [within <seconds, up to " + MAX_MEET_WAIT_SECONDS + ">]");
        return true;
    }

    /** Limits one resident to swords for a live test, or gives its weapons back. */
    private boolean melee(final CommandSender sender, final String[] arguments) {
        if (arguments.length != 3 || !List.of("on", "off").contains(arguments[2].toLowerCase(Locale.ROOT))) {
            sender.sendMessage("Usage: /villagers melee <actor id prefix> <on|off>");
            return true;
        }
        final boolean on = "on".equalsIgnoreCase(arguments[2]);
        final Optional<String> name = this.meleeOnly.apply(arguments[1], on);
        sender.sendMessage(name.map(found -> found + (on ? " fights with swords only" : " has its weapons back")
            + " from the next reconcile.").orElse("No resident's actor id starts with " + arguments[1] + "."));
        return true;
    }

    private boolean park(final CommandSender sender) {
        final VillagerResidentParking.ParkResult result;
        try {
            result = this.parking.park(this.stopEverything);
        } catch (IOException failure) {
            sender.sendMessage("Could not record the park; nothing was removed: " + failure.getMessage());
            return true;
        }
        sender.sendMessage(
            "Villagers residents parked: removed=" + result.removed() + " failed=" + result.failed()
                + " listing=" + (result.listingComplete() ? "complete" : "incomplete") + "."
        );
        return true;
    }

    private boolean unpark(final CommandSender sender) {
        try {
            if (!this.parking.unpark()) {
                sender.sendMessage("Villagers residents are not parked (state="
                    + this.parking.state().name().toLowerCase(Locale.ROOT) + ").");
                return true;
            }
        } catch (IOException failure) {
            sender.sendMessage("Could not record the restore: " + failure.getMessage());
            return true;
        }
        sender.sendMessage("Villagers residents are being restored: " + this.roster.size() + " in the roster.");
        return true;
    }

    private boolean labels(final CommandSender sender, final String label, final String[] arguments) {
        if (!sender.hasPermission(LABEL_PERMISSION)) {
            sender.sendMessage("You do not have permission to change resident labels.");
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only a player can choose whether to see resident labels.");
            return true;
        }
        if (!this.perPlayerLabels) {
            sender.sendMessage("Resident names are shown to everyone on this server; per-player labels are off.");
            return true;
        }
        if (arguments.length != 2 || !List.of("on", "off").contains(arguments[1].toLowerCase(Locale.ROOT))) {
            sender.sendMessage("Usage: /" + label + " labels <on|off>");
            return true;
        }
        final boolean visible = "on".equalsIgnoreCase(arguments[1]);
        try {
            if (this.labels.setVisible(player.getUniqueId(), visible)) {
                this.labelsChanged.run();
            }
        } catch (IOException failure) {
            sender.sendMessage("Could not save your label preference: " + failure.getMessage());
            return true;
        }
        sender.sendMessage(visible ? "Resident labels are shown to you." : "Resident labels are hidden from you.");
        return true;
    }

    private boolean status(final CommandSender sender) {
        final List<VillagerReplacementDebt> debts = this.replacements.pendingDebts();
        sender.sendMessage(
            "Village residents: " + this.roster.size() + "; pending replacements: " + debts.size()
                + "; parking: " + this.parking.state().name().toLowerCase(Locale.ROOT)
                + (this.parking.restoringCount() > 0 ? " (" + this.parking.restoringCount() + " restoring)" : "")
        );
        for (VillagerReplacementDebt debt : debts) {
            sender.sendMessage(
                "- bed=" + debt.bedSlotKey()
                    + " role=" + debt.owner().professionId()
                    + " gender=" + debt.owner().genderId()
                    + " deceased=" + debt.deceasedName()
                    + " replacement=" + debt.replacementName()
                    + " started=" + debt.provisioningStarted()
                    + this.replacements.lastAdmissionRefusal(debt.bedSlotKey())
                        .map(refusal -> " last_admission_refusal=" + refusal).orElse("")
            );
        }
        return true;
    }

    private boolean residents(final CommandSender sender) {
        final List<VillagerResident> residents = this.roster.all();
        sender.sendMessage("Village residents: " + residents.size());
        for (VillagerResident resident : residents) {
            sender.sendMessage(this.residentLines.line(resident));
        }
        return true;
    }

    private boolean wishes(final CommandSender sender, final String label, final String[] arguments) {
        if (arguments.length != 2) {
            sender.sendMessage("Usage: /" + label + " wishes <resident name>");
            return true;
        }
        final List<VillagerResident> named = this.roster.all().stream()
            .filter(resident -> resident.identityName().equalsIgnoreCase(arguments[1]))
            .toList();
        if (named.isEmpty()) {
            sender.sendMessage("No resident is named " + arguments[1] + ".");
            return true;
        }
        for (VillagerResident resident : named) {
            final ApiResult<List<VillagerWish>> result = this.wishlists.apply(resident.actorId());
            if (!result.succeeded()) {
                sender.sendMessage(resident.identityName() + ": wishlist unavailable (" + result.code() + ").");
                continue;
            }
            final List<VillagerWish> wishes = result.value().orElse(List.of());
            sender.sendMessage(resident.identityName() + " (" + resident.owner().professionId() + "): " + wishes.size() + " wishes");
            // What it carries, item by item (Minds' scout, 2026-11-14: no read said what a village's dirt was, pockets and all).
            sender.sendMessage("- carries: " + this.inventory.snapshot(resident.actorId()).value()
                .map(snapshot -> new java.util.TreeMap<>(snapshot.aggregateCounts().entrySet().stream().collect(
                    java.util.stream.Collectors.toMap(entry -> entry.getKey().value(), Map.Entry::getValue))).toString())
                .orElse("not known (no body to read)"));
            for (VillagerWish wish : wishes) {
                sender.sendMessage("- " + wish.kind().name().toLowerCase(Locale.ROOT) + " "
                    + wish.purpose().name().toLowerCase(Locale.ROOT) + " "
                    // A food wish is filled by any food; naming its first item read as "eats only bread" (Minds, 2026-11-12).
                    // A tool wish likewise: "stone_axe" read as if a wooden axe would not do.
                    + (wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD ? "any food"
                        : wish.accepted().size() > 1 && !ai.epic.villagers.role.VillagerNeedsPolicy.kindName(wish).contains(":") ? "any " + ai.epic.villagers.role.VillagerNeedsPolicy.kindName(wish)
                        : wish.preferred().value())
                    + " " + wish.held() + "/" + wish.wanted() + ": " + wish.reason());
            }
        }
        return true;
    }

    private boolean runOne(final CommandSender sender) {
        final ai.epic.villagers.population.VillagerReplacementSummary result =
            this.replacements.forceOne();
        sender.sendMessage(
            "Village replacement: code=" + result.code()
                + " pending=" + result.pending()
                + " spawned=" + result.spawned()
                + (result.actorId() == null ? "" : " actor=" + result.actorId())
                + (result.replacementName().isBlank() ? "" : " name=" + result.replacementName())
                + " message=" + result.message()
        );
        return true;
    }

    private boolean recover(
        final CommandSender sender,
        final String label,
        final String[] arguments
    ) {
        if (arguments.length != 9) {
            sender.sendMessage(usage(label));
            return true;
        }
        final World world = resolveWorld(arguments[1]);
        final Integer requestedX = integer(arguments[2]);
        final Integer requestedY = integer(arguments[3]);
        final Integer requestedZ = integer(arguments[4]);
        if (world == null || requestedX == null || requestedY == null || requestedZ == null) {
            sender.sendMessage("A loaded world and integer bed coordinates are required.");
            return true;
        }
        if (!world.isChunkLoaded(requestedX >> 4, requestedZ >> 4)) {
            sender.sendMessage("The replacement bed chunk must already be loaded.");
            return true;
        }
        final Block requestedBed = world.getBlockAt(requestedX, requestedY, requestedZ);
        if (!VillagerBedBlocks.isBed(requestedBed.getType())
            || !(requestedBed.getBlockData() instanceof Bed bedData)) {
            sender.sendMessage("The exact recovery coordinates do not contain a bed.");
            return true;
        }
        final Block canonicalBed = bedData.getPart() == Bed.Part.HEAD
            ? requestedBed
            : requestedBed.getRelative(bedData.getFacing());
        final String gender = arguments[6].toLowerCase(Locale.ROOT);
        if (!List.of("male", "female").contains(gender)) {
            sender.sendMessage("Gender must be male or female.");
            return true;
        }
        final VillagerScheduleKind schedule;
        try {
            schedule = VillagerScheduleKind.parse(arguments[7]);
        } catch (IllegalArgumentException failure) {
            sender.sendMessage("Unknown Villagers schedule: " + arguments[7]);
            return true;
        }
        final VillageBedOwnerKey owner;
        try {
            owner = new VillageBedOwnerKey(
                world.getUID(),
                canonicalBed.getX(),
                canonicalBed.getY(),
                canonicalBed.getZ(),
                arguments[5],
                gender
            );
        } catch (IllegalArgumentException failure) {
            sender.sendMessage("Invalid replacement owner: " + failure.getMessage());
            return true;
        }
        final VillagerReplacementCoordinator.QueueResult result =
            this.replacements.queueRecovery(owner, schedule, arguments[8]);
        sender.sendMessage(
            "Village replacement queue: code=" + result.code()
                + " accepted=" + result.accepted()
                + (result.debt() == null ? "" : " name=" + result.debt().replacementName())
                + " message=" + result.message()
        );
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public List<String> onTabComplete(
        final CommandSender sender,
        final Command command,
        final String alias,
        final String[] arguments
    ) {
        final List<String> candidates = new ArrayList<>();
        if (arguments.length == 1) {
            if (sender.hasPermission(PERMISSION)) {
                candidates.addAll(List.of("status", "residents", "dump", "forget", "wishes", "storage", "bedding", "boats", "pens", "farmproof", "store", "storelot", "carriedlot", "spawning", "walls", "plan", "run", "recover", "park", "unpark", "hostility",
                    "melee", "meet", "trade", "trader", "reconcile-load", "barricades", "guards", "kit", "unkit", "supply", "activity-log"));
            }
            if (this.perPlayerLabels && sender.hasPermission(LABEL_PERMISSION)) {
                candidates.add("labels");
            }
        } else if (arguments.length == 2 && ("labels".equalsIgnoreCase(arguments[0]) || "activity-log".equalsIgnoreCase(arguments[0]))) {
            candidates.addAll(List.of("on", "off"));
        } else if (arguments.length == 2 && "park".equalsIgnoreCase(arguments[0]) && sender.hasPermission(PERMISSION)) {
            candidates.add("status");
        } else if (arguments.length == 2 && "hostility".equalsIgnoreCase(arguments[0])) {
            candidates.addAll(List.of("list", "pardon"));
        } else if (arguments.length == 2 && "recover".equalsIgnoreCase(arguments[0])) {
            Bukkit.getWorlds().stream().map(World::getName).forEach(candidates::add);
        } else if (arguments.length == 6 && "recover".equalsIgnoreCase(arguments[0])) {
            candidates.addAll(List.of("farmer", "forester", "miner", "guard"));
        } else if (arguments.length == 7 && "recover".equalsIgnoreCase(arguments[0])) {
            candidates.addAll(List.of("male", "female"));
        } else if (arguments.length == 8 && "recover".equalsIgnoreCase(arguments[0])) {
            for (VillagerScheduleKind kind : VillagerScheduleKind.values()) {
                candidates.add(kind.name().toLowerCase(Locale.ROOT));
            }
        }
        final String prefix = arguments.length == 0
            ? ""
            : arguments[arguments.length - 1].toLowerCase(Locale.ROOT);
        return candidates.stream()
            .filter(candidate -> candidate.toLowerCase(Locale.ROOT).startsWith(prefix))
            .toList();
    }

    private static World resolveWorld(final String value) {
        final World named = Bukkit.getWorld(value);
        if (named != null) {
            return named;
        }
        try {
            return Bukkit.getWorld(UUID.fromString(value));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Integer integer(final String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String usage(final String label) {
        return "Usage: /" + label + " <status|residents|dump <village key>|forget <village key> [fingerprint]|forget list|forget restore <village key>|wishes <name>|storage <name> [wish <item_key> [count]|wish clear]|bedding <name>|pens <name>|store <name> <item_key> [page]|carriedlot <name> <buyer UUID> [item_key]|storelot <name> <buyer UUID> [item_key]|spawning|meet <resident> <resident>|meet near [within <seconds>]|walls|plan|run|park|unpark|hostility <list|pardon <player>>|activity-log [on|off]|labels <on|off>|recover "
            + "<world> <bedX> <bedY> <bedZ> <profession> <male|female> "
            + "<schedule> <deceasedName>>";
    }
}
