package ai.epic.villagers;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.MobTargeting;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.behavior.VillagerBehaviorRegistry;
import ai.epic.villagers.command.VillagerOperatorCommand;
import ai.epic.villagers.core.EpicAiCoreAccess;
import ai.epic.villagers.core.VillagerCoreContract;
import ai.epic.villagers.defence.VillagerHostilityStore;
import ai.epic.villagers.defence.VillagerKnownPlayers;
import ai.epic.villagers.defence.VillagerVillageDefence;
import ai.epic.villagers.economy.VillagerEconomySettings;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerPopulationCoordinator;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentProvisioner;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerSkinCatalog;
import ai.epic.villagers.runtime.VillagerBehaviorSettings;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerRequestRegistry;
import ai.epic.villagers.runtime.VillagerRequestSettings;
import ai.epic.villagers.runtime.VillagerRuntimeHost;
import ai.epic.villagers.service.DefaultEpicAiVillagersApi;
import ai.epic.villagers.service.DefaultVillagerEngagementService;
import ai.epic.villagers.service.DefaultVillagerRequestService;
import ai.epic.villagers.service.DefaultVillagerResidentService;
import ai.epic.villagers.service.VillagerResidentEventPublisher;
import ai.epic.villagers.service.VillagerResidentProfiles;
import ai.epic.villagers.tools.VillageToolOwners;
import ai.epic.villagers.tools.VillageToolStartup;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Composition root of the optional EpicAI village-character behavior pack.
 *
 * <p>Enabling validates the EpicAI-Core API generation and required platform capabilities,
 * reads {@code config.yml} (the label mode, the {@link VillagerBehaviorSettings}, the
 * {@link VillagerEconomySettings} and the {@link VillagerRequestSettings}, an out-of-range value
 * falling back to its default with a warning), loads the bundled trade catalog, optional resident skins,
 * and players' label preferences, reads what things are worth from Core's economy service, loads the durable resident roster, population, parking, and village hostility
 * state, registers the {@link VillagerVillageDefence} listener and the direct resident trade picker, publishes the
 * {@link EpicAiVillagersApi} root over them (with the {@link VillagerRequestRegistry} its
 * request service shares with the host, characters' stored dispositions, which it forgets as
 * characters retire, and the names a consumer gives villages, which it drops once a village has no
 * recorded resident left), wires the operator command, names the server's string-from-wool recipe for the crafters,
 * registering the plugin's own when the server has none and removing it again on disable
 * ({@link ai.epic.villagers.runtime.VillagerStringRecipe}), and starts the
 * runtime host, which subscribes to Core's event stream. The root is registered before the
 * host starts so a dependent plugin enabling next can resolve it; activity reads answer
 * {@code UNAVAILABLE} until the host's first complete pass. Any validation failure, including
 * a refused event subscription, disables the plugin; nothing here controls an actor
 * directly.</p>
 *
 * <p>Last of all, when {@code ai-tools.access} allows it, it opens the AI tools over the same
 * owners the command uses ({@link VillageToolStartup}); disabling closes them first.</p>
 */
public final class EpicAiVillagersPlugin extends JavaPlugin {
    private VillagerRuntimeHost runtimeHost;
    private ai.epic.villagers.runtime.VillagerTradeGesture tradeGesture;
    private ai.epic.villagers.runtime.VillagerFoundProperty foundProperty;
    private ai.epic.villagers.runtime.VillagerWarningPresentations warningPresentations;
    private ai.epic.villagers.runtime.VillagerStringRecipe stringRecipe;
    private VillagerResidentEventPublisher events;
    private ai.epic.villagers.storage.VillagerDatabase database;
    private Runnable closeAiTools = () -> { };

    @Override
    public void onEnable() {
        final EpicAiCoreApi coreApi = EpicAiCoreAccess.resolve(this.getServer()).orElse(null);
        if (coreApi == null) {
            this.getLogger().severe(
                "EpicAI-Core did not register EpicAiCoreApi; disabling EpicAI Villagers."
            );
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final var versionIssue = VillagerCoreContract.incompatibility(coreApi.apiVersion());
        if (versionIssue.isPresent()) {
            this.getLogger().severe(versionIssue.orElseThrow());
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final VillagerBehaviorRegistry behaviors = VillagerBehaviorRegistry.builtIns();
        final Set<ActorCapability> platform = coreApi.capabilities().platformCapabilities();
        final Set<ActorCapability> missing = behaviors.missingCoreCapabilities(platform);
        if (!missing.isEmpty()) {
            this.getLogger().severe(
                "EpicAI-Core is missing required platform capabilities " + missing
                    + "; disabling EpicAI Villagers."
            );
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // What things are worth is Core's economy (Core API 2.120; the maintainer, 2026-11-13); Villagers keeps only which roles make
        // which item, for the own-make share, and reads values and factors from Core for each decision.
        final ai.epic.villagers.economy.VillagerTradeValues tradeValues;
        final ai.epic.villagers.economy.VillagerItemMakers makers;
        try {
            makers = ai.epic.villagers.economy.VillagerItemMakers.load(this.getClassLoader());
            tradeValues = new ai.epic.villagers.economy.VillagerTradeValues(coreApi.economy()::snapshot, Bukkit::getCurrentTick,
                makers, this.getLogger());
        } catch (IOException | RuntimeException failure) {
            this.getLogger().severe("EpicAI Villagers could not load its makers table: " + failure.getMessage());
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.saveDefaultConfig();
        // The database opens first, so that what a replaced world left is cleared before any store loads from it.
        try {
            this.database = ai.epic.villagers.storage.VillagerDatabase.open(
                this.getDataFolder().toPath().resolve(ai.epic.villagers.storage.VillagerDatabase.FILE_NAME)
            );
        } catch (IOException failure) {
            this.getLogger().severe("EpicAI Villagers could not open its database: " + failure.getMessage());
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // A new world in place of one its villages lived in: what Villagers kept of the old one goes before any store
        // loads ("Automatic on a new world"). Core's record of every replacement it has seen, kept across
        // restarts, names the old ids; a world Core first records, or an unchanged one, clears nothing.
        try {
            ai.epic.villagers.storage.VillagerWorldReset.run(this.database, this.getDataFolder().toPath(),
                ai.epic.villagers.storage.VillagerWorldReset.fromCore(coreApi.worlds()::replacements), this.getLogger());
        } catch (IOException failure) {
            // Nothing was cleared: the old data loads, which a later start may clear once Core answers.
            this.getLogger().warning("EpicAI Villagers could not check for a replaced world (" + failure.getMessage()
                + "); it loads what it kept as it is.");
        }
        // What is still saved of villages an operator had forgotten goes here, while no store has loaded it.
        try {
            final var purged = ai.epic.villagers.storage.VillagerVillageForget.purge(this.database);
            if (!purged.isEmpty()) {
                this.getLogger().warning("EpicAI Villagers deleted the saved records of forgotten villages: " + purged + ".");
            }
        } catch (IOException failure) {
            this.getLogger().severe("EpicAI Villagers could not delete forgotten villages' saved records; they load as they are and"
                + " the next start tries again: " + failure.getMessage());
        }
        // Each bed's village, kept, so that a village keeps its key as beds join or leave it.
        final ai.epic.villagers.runtime.VillagerVillageKeys villageKeys;
        try {
            villageKeys = ai.epic.villagers.runtime.VillagerVillageKeys.load(this.database, this.getLogger());
            ai.epic.villagers.runtime.VillagerVillageClusterSupport.keyMemory(villageKeys);
        } catch (IOException failure) {
            this.getLogger().severe("EpicAI Villagers could not read its village keys: " + failure.getMessage());
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // What a village wrote under an earlier key before its key was kept moves to the kept one, once.
        try {
            ai.epic.villagers.runtime.VillagerVillageKeyMigration.run(this.database, this.getLogger());
        } catch (IOException failure) {
            this.getLogger().warning("EpicAI Villagers could not move rows left under villages' earlier keys (" + failure.getMessage()
                + "); they stay where they are, and the move is tried again at the next start.");
        }
        final boolean perPlayerLabels = this.getConfig().getBoolean("labels.per-player", false);
        final VillagerBehaviorSettings settings = this.behaviorSettings();
        final VillagerResidentPresentation presentation;
        final VillagerLabelPreferences labelPreferences;
        try {
            final VillagerSkinCatalog skins = VillagerSkinCatalog.load(this.getClassLoader());
            presentation = new VillagerResidentPresentation(skins, perPlayerLabels);
            labelPreferences = VillagerLabelPreferences.load(
                this.getDataFolder().toPath().resolve(VillagerLabelPreferences.FILE_NAME)
            );
            this.getLogger().info(
                "EpicAI Villagers loaded " + skins.size() + " resident skins; per-player labels are "
                    + (perPlayerLabels ? "on." : "off.")
            );
        } catch (IOException | RuntimeException failure) {
            this.getLogger().severe(
                "EpicAI Villagers could not load its resident skins or label preferences: "
                    + failure.getMessage()
            );
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final VillagerResidentRoster roster;
        final VillagerReplacementCoordinator replacements;
        final ai.epic.villagers.population.VillagerForgottenVillages forgotten;
        final ai.epic.villagers.population.VillagerLostBeds lostBeds;
        final VillagerPopulationCoordinator population;
        final VillagerResidentParking parking;
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();
        final VillagerResidentProfiles profiles;
        final VillagerVillageDefence defence;
        try {
            roster = VillagerResidentRoster.load(this.database);
            profiles = new VillagerResidentProfiles(roster);
            this.events = new VillagerResidentEventPublisher(
                profiles, Bukkit::getCurrentTick, Instant::now, this.getLogger(),this.database,Bukkit::isPrimaryThread
            );
            roster.attach(this.events);
            replacements = VillagerReplacementCoordinator.load(
                this, coreApi, roster, directory, this.events, presentation, this.database
            );
            this.events.membership(villageKey->{
                final var pending=replacements.pendingDebts();
                final var members=profiles.all().stream().filter(member->member.villageKey().equals(villageKey))
                    .filter(member->pending.stream().noneMatch(debt->debt.bedSlotKey().equals(member.bedSlotKey()) && !debt.replacementId().equals(member.identityId())))
                    .map(member->new ai.epic.villagers.api.VillagerEventWitness(member.actorId(),member.identityId())).toList();
                return members.size()>ai.epic.villagers.api.VillagerEventService.MAX_EVENT_MEMBERS ? java.util.Optional.empty() : java.util.Optional.of(members);
            });
            forgotten = new ai.epic.villagers.population.VillagerForgottenVillages(
                new ai.epic.villagers.storage.VillagerVillageForget(this.database), villageKeys::keyOf, coreApi.actors(), roster,
                replacements, Instant::now, this.getLogger());
            lostBeds = ai.epic.villagers.population.VillagerLostBeds.paper(coreApi.actors(), roster, forgotten, Bukkit::getWorld,
                () -> replacements.pendingDebts().stream().map(debt -> debt.bedSlotKey()).collect(java.util.stream.Collectors.toSet()),
                this.getLogger());
            population = VillagerPopulationCoordinator.load(
                this, coreApi, replacements, roster, presentation, forgotten, lostBeds
            );
            parking = VillagerResidentParking.load(
                this.getDataFolder().toPath().resolve(VillagerResidentParking.FILE_NAME),
                coreApi.actors(), coreApi.mannequins(), coreApi.inventory(), coreApi.state(), roster,
                new VillagerResidentProvisioner(coreApi.mannequins(), coreApi.actors(), presentation),
                Bukkit::getWorld, this.getLogger()
            );
            final VillagerHostilityStore hostility = new VillagerHostilityStore(
                this.getDataFolder().toPath().resolve(VillagerHostilityStore.FILE_NAME)
            );
            defence = new VillagerVillageDefence(hostility.load(), hostility, VillagerKnownPlayers.paper(), this.getLogger());
        } catch (IOException failure) {
            this.getLogger().severe(
                "EpicAI Villagers could not load durable population state: "
                    + failure.getMessage()
            );
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final PluginCommand command = this.getCommand("epicaivillagers");
        if (command == null) {
            this.getLogger().severe("The EpicAI Villagers command is not registered.");
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        final ai.epic.villagers.runtime.VillagerActivityLogger activity = new ai.epic.villagers.runtime.VillagerActivityLogger(
            this.getLogger(), this.getConfig().getBoolean("logging.activity", false));
        try {
            activity.keepChoiceIn(this.database);
        } catch (java.io.IOException failure) {
            this.getLogger().warning("The operator's last choice of activity lines could not be read (" + failure.getMessage()
                + "); logging.activity sets them for this run.");
        }
        final ai.epic.villagers.population.VillagerVillageNameStore villageNames = this.villageNames(profiles);
        // A village's key with the name a consumer gave it beside it, for the operator's lists.
        final java.util.function.UnaryOperator<String> named = village ->
            villageNames.name(village).map(name -> village + " (" + name + ")").orElse(village);
        final VillagerOperatorCommand handler = new VillagerOperatorCommand(
            replacements, roster, labelPreferences, perPlayerLabels,
            () -> Optional.ofNullable(this.runtimeHost).ifPresent(VillagerRuntimeHost::refreshLabels),
            coreApi.actors(), coreApi.mannequins(), coreApi.inventory(), parking,
            () -> {
                Optional.ofNullable(this.runtimeHost).ifPresent(VillagerRuntimeHost::suspendBehaviors);
                return java.util.stream.Stream.of(population.suspend(), replacements.suspend())
                    .flatMap(Optional::stream)
                    .toList();
            },
            defence,
            actorId -> Optional.ofNullable(this.runtimeHost)
                .map(host -> host.views().wishlists().wishes(actorId))
                .orElseGet(() -> ai.epic.core.api.ApiResult.failure(
                    ai.epic.core.api.ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The runtime has not started."
                )),
            () -> Optional.ofNullable(this.runtimeHost)
                .map(host -> {
                    final java.util.Map<String, String> described = new java.util.TreeMap<>();
                    host.walls().plans().forEach((village, plan) ->
                        described.put(named.apply(village), ai.epic.villagers.runtime.VillagerWallPlans.summary(plan)));
                    return (java.util.Map<String, String>) described;
                })
                .orElse(java.util.Map.of()),
            () -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().planSummary().stream()
                .map(line -> {
                    // A plan line begins with its village's key; the name a consumer gave the village goes beside it.
                    final int colon = line.startsWith(" ") ? -1 : line.indexOf(": ");
                    return colon < 0 ? line : named.apply(line.substring(0, colon)) + line.substring(colon);
                }).toList()).orElse(java.util.List.of()),
            (prefix, on) -> Optional.ofNullable(this.runtimeHost).flatMap(host -> host.levers().meleeOnly(prefix, on)),
            (first, second) -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().meet(first, second))
                .orElse("The Villagers runtime is not running."),
            (player, seconds) -> Optional.ofNullable(this.runtimeHost).ifPresentOrElse(
                host -> host.levers().meetNear(() -> player.isOnline() ? Optional.of(player.getLocation()) : Optional.empty(), seconds * 20L,
                    player::sendMessage),
                () -> player.sendMessage("The Villagers runtime is not running.")),
            (player, stage) -> Optional.ofNullable(this.runtimeHost)
                .map(host -> stage ? host.levers().tradeStage(player.getLocation()) : host.levers().tradeNear(player.getLocation()))
                .orElse("The Villagers runtime is not running."),
            (player, cell) -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().barricades(player.getLocation(), cell))
                .orElse(java.util.List.of("The Villagers runtime is not running.")),
            (player, point) -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().guards(player.getLocation(), point))
                .orElse(java.util.List.of("The Villagers runtime is not running.")),
            (player, arguments) -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().trader(player.getLocation(),
                    arguments.length == 3 && !"send-as".equalsIgnoreCase(arguments[1]) ? Optional.of(arguments[2]) : Optional.empty(),
                    arguments.length == 3 && "send-as".equalsIgnoreCase(arguments[1]) ? Optional.of(arguments[2]) : Optional.empty(),
                    arguments.length > 1 && !"plan".equalsIgnoreCase(arguments[1]),
                    arguments.length > 1 && "plan".equalsIgnoreCase(arguments[1])))
                .orElse(java.util.List.of("The Villagers runtime is not running.")),
            activity
        );
        final var villageDump=new ai.epic.villagers.storage.VillagerVillageDump(this.database,this.getDataFolder().toPath().resolve("record-dumps"));
        handler.villageDump(arguments->{
            try {
                final var report=villageDump.capture(arguments[1]);
                return java.util.List.of("Village record dump "+report.file()+" rows="+report.rows()+" bytes="+report.bytes()+" sha256="+report.sha256(),
                    "Scope: direct village records and current recorded members; unscoped tables="+report.unscoped()+". No state changed.");
            }catch(java.io.IOException failure){return java.util.List.of("Village record dump refused: "+failure.getMessage());}
        });
        handler.villageForget(arguments->arguments.length==2&&"list".equalsIgnoreCase(arguments[1])?java.util.stream.Stream.concat(forgotten.listing().stream(),
                Optional.ofNullable(this.runtimeHost).map(host->host.relocations().lines()).orElse(java.util.List.of()).stream()).toList()
            :arguments.length==3&&"restore".equalsIgnoreCase(arguments[1])?forgotten.restore(arguments[2])
            :arguments.length==2?forgotten.preview(arguments[1]):forgotten.confirm(arguments[1],arguments[2]));
        handler.tradeBuyer(player -> Optional.ofNullable(this.runtimeHost).map(host -> host.levers().tradeStage(player.getLocation(), true))
            .orElse("The Villagers runtime is not running."));
        handler.encounterStatus(id -> Optional.ofNullable(this.runtimeHost)
            .map(host -> host.views().encounters().statusLines(id, org.bukkit.Bukkit.getCurrentTick()))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.personalStorageReport(name -> Optional.ofNullable(this.runtimeHost).map(host -> host.personalStorageReport(name))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        final var quoteLever = new ai.epic.villagers.service.VillagerQuoteRefusalLever();
        handler.quoteLever(arguments -> {
            final var quoted = roster.all().stream().filter(resident -> resident.identityName().equalsIgnoreCase(arguments[1])).toList();
            if (quoted.size() != 1) { return java.util.List.of("The quote test lever needs one resident quoted " + arguments[1] + "; matches=" + quoted.size()); }
            try {
                final int times = "clear".equalsIgnoreCase(arguments[2]) ? 0 : arguments.length > 3 ? Integer.parseInt(arguments[3]) : 1;
                final int set = quoteLever.set(quoted.getFirst().actorId(), times);
                return java.util.List.of(set == 0 ? "Quote test lever cleared for " + quoted.getFirst().identityName() + "."
                    : "Quote test lever set: the next " + set + " public trade quote(s) for " + quoted.getFirst().identityName()
                        + " refuse with price_too_low and the asked payment doubled. This is a test lever: nothing is moved, opened or"
                        + " priced, and no other judgement changes. It ends when used, on clear or at a stop.");
            } catch (NumberFormatException malformed) { return java.util.List.of("The quote test lever takes a whole number of times."); }
        });
        handler.personalStorageWish(arguments -> Optional.ofNullable(this.runtimeHost).map(host -> host.personalStorageWish(arguments))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.beddingReport(name -> Optional.ofNullable(this.runtimeHost).map(host -> host.beddingReport(name))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.farmCropProof(name->Optional.ofNullable(this.runtimeHost).map(host->host.farmCropProof(name))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.boatReport(name -> Optional.ofNullable(this.runtimeHost).map(host -> host.boatTravelReport(name))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.penReport(name -> Optional.ofNullable(this.runtimeHost).map(host -> host.animalPensReport(name))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.storeReport(arguments -> Optional.ofNullable(this.runtimeHost).map(host -> host.storeReport(arguments))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.naturalSpawningReport(arguments->Optional.ofNullable(this.runtimeHost).map(host->host.naturalSpawningReport(arguments))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.tradeLotsReport(arguments->Optional.ofNullable(this.runtimeHost).map(host->host.tradeLotsReport(arguments))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.reconcileLoad(arguments -> Optional.ofNullable(this.runtimeHost).map(host -> host.reconcileLoad(arguments))
            .orElse(java.util.List.of("The Villagers runtime is not running.")));
        handler.residentVillages(resident -> named.apply(profiles.of(resident).villageKey()));
        command.setTabCompleter(handler);

        final ai.epic.villagers.population.VillagerDispositionStore dispositions = this.dispositions(roster);
        final ai.epic.villagers.population.VillagerRelationsStore relations = this.relations(roster);
        final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry(this.talkTicks(), this.graceTicks());
        final VillagerRequestRegistry requests = new VillagerRequestRegistry(this.getLogger());
        final ai.epic.villagers.service.DefaultVillagerEncounterService encounterService =
            new ai.epic.villagers.service.DefaultVillagerEncounterService(
                () -> Optional.ofNullable(this.runtimeHost).map(host -> host.views().encounters()),
                Bukkit::getCurrentTick, Instant::now, Bukkit::isPrimaryThread, this.getLogger()
            );
        this.warningPresentations = new ai.epic.villagers.runtime.VillagerWarningPresentations(
            actor -> profiles.all().stream().filter(profile -> profile.actorId().equals(actor)).findFirst(),
            id -> Bukkit.getPlayer(id) != null, Bukkit::isPrimaryThread);
        this.getServer().getPluginManager().registerEvents(
            new ai.epic.villagers.service.VillagerWarningPresenterLifecycle(this.warningPresentations), this);
        this.foundProperty = new ai.epic.villagers.runtime.VillagerFoundProperty(this.database,coreApi.inventory(),
            Bukkit::isPrimaryThread,id -> Bukkit.getPlayer(id) != null,
            ai.epic.villagers.runtime.VillagerGroundFinds::offer,this.getLogger());
        final EpicAiVillagersApi villagersApi = new DefaultEpicAiVillagersApi(
            new DefaultVillagerResidentService(
                roster,
                coreApi.actors(),
                profiles,
                () -> Optional.ofNullable(this.runtimeHost).map(VillagerRuntimeHost::views),
                Bukkit::isPrimaryThread
            ),
            new DefaultVillagerEngagementService(
                engagements, directory, requests, actorId -> Optional.ofNullable(this.runtimeHost)
                    .flatMap(host -> host.pendingForTalk(actorId)), Bukkit::getCurrentTick, Bukkit::isPrimaryThread
            ),
            this.events,
            new DefaultVillagerRequestService(
                requests, () -> Optional.ofNullable(this.runtimeHost).map(host -> host.views().requests()), Bukkit::isPrimaryThread,
                quoteLever
            ),
            new ai.epic.villagers.service.DefaultVillagerDispositionService(
                dispositions, roster, Bukkit::isPrimaryThread, this.getLogger()
            ),
            encounterService,
            new ai.epic.villagers.service.DefaultVillagerSpeechService(
                engagements,
                () -> Optional.ofNullable(this.runtimeHost).map(host -> host.views().encounters()),
                () -> Optional.ofNullable(this.runtimeHost).map(host -> host.views().speech()),
                Bukkit::getCurrentTick, Bukkit::isPrimaryThread
            ),
            this.warningPresentations,
            new ai.epic.villagers.service.DefaultVillagerVillageService(
                villageNames, profiles,
                () -> Optional.ofNullable(this.runtimeHost).map(host -> host.views().descriptions()),
                this.events::named, () -> Optional.ofNullable(this.runtimeHost).map(host -> host.traders()),
                Bukkit::isPrimaryThread, this.getLogger()
            ),
            new ai.epic.villagers.service.DefaultVillagerRelationsService(relations, roster, Bukkit::isPrimaryThread, this.getLogger()),
            foundProperty
        );
        handler.villageDescription(key -> {
            final var result = villagersApi.villages().description(key);
            return result.value().map(description -> "village=" + key + " crafter_roles=" + description.crafterRoles()
                + " cannot_make=" + description.cannotMake())
                .orElseGet(() -> "village=" + key + " description_outcome=" + result.outcome());
        });
        this.getServer().getServicesManager().register(
            EpicAiVillagersApi.class, villagersApi, this, ServicePriority.Normal
        );

        this.runtimeHost = new VillagerRuntimeHost(
            this, coreApi, roster, directory, replacements, population, engagements, presentation,
            labelPreferences, settings, this.economySettings(), parking, defence, this.database, activity, requests,
            this.requestSettings(), dispositions, tradeValues, villageNames::name, this.warningPresentations
        );
        this.events.connectPlayerWindows(this.runtimeHost);
        this.tradeGesture = new ai.epic.villagers.runtime.VillagerTradeGesture(this, villagersApi.residents(),
            () -> this.runtimeHost == null ? null : this.runtimeHost.views().requests());
        this.getServer().getPluginManager().registerEvents(this.tradeGesture, this);
        var groundFinds = new ai.epic.villagers.runtime.VillagerGroundFinds(this,coreApi.inventory(),villagersApi.residents(),
            () -> this.runtimeHost == null ? null : this.runtimeHost.views().requests(),foundProperty);
        this.getServer().getPluginManager().registerEvents(groundFinds,this);
        command.setExecutor((sender, cmd, label, args) ->
            groundFinds.command(sender,args) || handler.onCommand(sender,cmd,label,args));
        this.runtimeHost.forgottenVillages(forgotten::sweep, forgotten::forgotten);
        this.runtimeHost.lostBeds(lostBeds::tick);
        forgotten.relocator(this.runtimeHost.relocations());
        lostBeds.onLeft(this.runtimeHost.relocations()::left);
        this.runtimeHost.onVillageEvents(this.events);
        this.runtimeHost.residentEventMaintenance(this.events::maintenance);
        // Release the departing character's perch and obligations before another character uses its bed actor.
        final VillagerRuntimeHost host = this.runtimeHost;
        this.events.subscribe(event -> {
            switch (event.kind()) {
                case DIED, REMOVED -> host.characterDeparted(event.resident());
                case REPLACED -> event.predecessor().ifPresent(host::characterDeparted);
                default -> {
                }
            }
        });
        this.runtimeHost.onResidentHunger(this.events::hunger);
        // Friends and pastimes are acted on in free time only while leisure is on; off, every resident behaves as with none.
        this.runtimeHost.relations(this.getConfig().getBoolean("leisure.enabled", false) ? relations::of
            : identity -> ai.epic.villagers.api.VillagerRelations.NONE);
        this.runtimeHost.onEncounterEvents(encounterService);
        this.getServer().getPluginManager().registerEvents(defence, this);
        // Sheep's wool can be crafted into string: by the server's own recipe when it has one, else ours.
        this.stringRecipe = ai.epic.villagers.runtime.VillagerStringRecipe.paper(this);
        ai.epic.villagers.role.VillagerCraftingRecipes.stringRecipe(this.stringRecipe.enable());
        try {
            this.runtimeHost.start();
        } catch (IllegalStateException failure) {
            this.runtimeHost = null;
            this.getLogger().severe(failure.getMessage() + "; disabling EpicAI Villagers.");
            this.getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.getLogger().info(
            "EpicAI Villagers enabled against EpicAI-Core API " + coreApi.apiVersion()
                + " publishing Villagers API " + villagersApi.apiVersion()
                + " with " + behaviors.behaviors().size() + " behavior definitions, "
                + roster.size() + " recorded residents, and trade values read from Core's economy"
                + tradeValues.now().map(valuation -> " (" + valuation.snapshot().values().size() + " priced)").orElse(" (not readable now)")
                + "."
        );
        this.closeAiTools = VillageToolStartup.open(this, new VillageToolOwners(this.getPluginMeta().getVersion(), coreApi.apiVersion(),
            this.database, roster, profiles, replacements, parking, forgotten, defence, lostBeds::bedless, villageNames::name, Bukkit::getWorld,
            () -> Optional.ofNullable(this.runtimeHost).map(VillagerRuntimeHost::reads), activity, System::currentTimeMillis));
    }

    @Override
    public void onDisable() {
        this.closeAiTools.run();
        if (this.tradeGesture != null) { this.tradeGesture.close(); this.tradeGesture = null; }
        if (this.foundProperty != null) {
            this.foundProperty.close();
            this.foundProperty = null;
        }
        if (this.warningPresentations != null) { this.warningPresentations.stop(); this.warningPresentations = null; }
        if (this.runtimeHost != null) {
            this.runtimeHost.stop();
            this.runtimeHost = null;
        }
        if (this.stringRecipe != null) { this.stringRecipe.disable(); this.stringRecipe = null; }
        if (this.events != null) {
            this.events.close();
            this.events = null;
        }
        ai.epic.villagers.runtime.VillagerVillageClusterSupport.keyMemory(
            ai.epic.villagers.runtime.VillagerVillageClusterSupport.KeyMemory.NONE);
        if (this.database != null) {
            this.database.close();
            this.database = null;
        }
        this.getServer().getServicesManager().unregisterAll(this);
    }

    /**
     * Loads characters' friends and pastimes (Villagers API 3.3) as {@link #dispositions} loads dispositions: for the
     * roster's characters, forgetting each character's once it dies, is replaced or is removed.
     */
    private ai.epic.villagers.population.VillagerRelationsStore relations(final VillagerResidentRoster roster) {
        final ai.epic.villagers.population.VillagerRelationsStore store = new ai.epic.villagers.population.VillagerRelationsStore(this.database);
        try {
            store.load(roster.all().stream().map(ai.epic.villagers.population.VillagerResident::identityId)
                .collect(java.util.stream.Collectors.toSet()));
        } catch (IOException failure) {
            this.getLogger().warning("Characters' friends and pastimes could not be read; every character has none: " + failure.getMessage());
        }
        this.events.subscribe(event -> {
            final java.util.Optional<java.util.UUID> retired = switch (event.kind()) {
                case DIED, REMOVED -> java.util.Optional.of(event.resident().identityId());
                case REPLACED -> event.predecessor().map(ai.epic.villagers.api.VillagerResidentProfile::identityId);
                default -> java.util.Optional.empty();
            };
            retired.ifPresent(identity -> {
                try {
                    store.forget(identity);
                } catch (IOException failure) {
                    this.getLogger().warning("Could not forget the friends and pastimes of " + identity + ": " + failure.getMessage());
                }
            });
        });
        return store;
    }

    /**
     * Loads characters' dispositions for the roster's characters and forgets each character's once it
     * dies, is replaced or is removed. An unreadable table is warned of and every character starts
     * neutral; a failed delete is warned of and retried at the next start, which drops rows of
     * characters no longer in the roster.
     */
    private ai.epic.villagers.population.VillagerDispositionStore dispositions(final VillagerResidentRoster roster) {
        final ai.epic.villagers.population.VillagerDispositionStore store =
            new ai.epic.villagers.population.VillagerDispositionStore(this.database);
        try {
            store.load(roster.all().stream().map(ai.epic.villagers.population.VillagerResident::identityId)
                .collect(java.util.stream.Collectors.toSet()));
        } catch (IOException failure) {
            this.getLogger().warning("Characters' dispositions could not be read; every character is neutral: " + failure.getMessage());
        }
        this.events.subscribe(event -> {
            final java.util.Optional<java.util.UUID> retired = switch (event.kind()) {
                case DIED, REMOVED -> java.util.Optional.of(event.resident().identityId());
                case REPLACED -> event.predecessor().map(ai.epic.villagers.api.VillagerResidentProfile::identityId);
                default -> java.util.Optional.empty();
            };
            retired.ifPresent(identity -> {
                try {
                    store.forget(identity);
                } catch (IOException failure) {
                    this.getLogger().warning("Could not forget the dispositions of " + identity + ": " + failure.getMessage());
                }
            });
        });
        return store;
    }

    /**
     * Loads the names a consumer gave villages and keeps each with its village as the roster
     * changes: a village's key is its lowest bed slot's, so a name follows its village's beds to a
     * new key ({@code VillagerVillageNameStore#follow}, a {@code NAMED} event for the new key), and
     * is dropped once none of its beds is recorded any more or its village merged into a larger
     * named one. Followed at start and on every recorded, replaced or removed resident. An
     * unreadable table is warned of and every village starts unnamed; a failed write is warned of
     * and tried again at the next roster change.
     */
    private ai.epic.villagers.population.VillagerVillageNameStore villageNames(final VillagerResidentProfiles profiles) {
        final ai.epic.villagers.population.VillagerVillageNameStore store =
            new ai.epic.villagers.population.VillagerVillageNameStore(this.database);
        // The same source the profiles' village keys come from, so the two never disagree.
        final java.util.function.Supplier<java.util.Map<String, String>> clusters = () -> profiles.all().stream()
            .collect(java.util.stream.Collectors.toMap(ai.epic.villagers.api.VillagerResidentProfile::bedSlotKey,
                ai.epic.villagers.api.VillagerResidentProfile::villageKey, (first, second) -> first));
        final java.util.function.Consumer<ai.epic.villagers.population.VillagerVillageNameStore.Followed> tell = followed -> {
            followed.dropped().forEach(drop -> this.getLogger().info("Village " + drop.villageKey() + " loses its name "
                + drop.name() + ": " + drop.why() + "."));
            followed.moved().forEach(move -> {
                this.getLogger().info("Village " + move.oldKey() + " is now " + move.newKey() + "; its name " + move.name()
                    + " follows it.");
                this.events.named(move.newKey(), Optional.of(move.name()));
            });
        };
        try {
            tell.accept(store.load(clusters.get()));
        } catch (IOException failure) {
            this.getLogger().warning("Village names could not be read; every village is unnamed: " + failure.getMessage());
        }
        this.events.subscribe(event -> {
            if (event.kind() == ai.epic.villagers.api.VillagerResidentEventKind.DIED) {
                return;
            }
            try {
                tell.accept(store.follow(clusters.get()));
            } catch (IOException failure) {
                this.getLogger().warning("Could not keep the villages' names with their villages: " + failure.getMessage());
            }
        });
        return store;
    }

    /** Reads the enabled request kinds, warning of each unknown name; the bundled list when the key is absent. */
    private VillagerRequestSettings requestSettings() {
        if (!this.getConfig().contains("requests.enabled-kinds")) {
            return VillagerRequestSettings.DEFAULTS;
        }
        return VillagerRequestSettings.parse(this.getConfig().getStringList("requests.enabled-kinds"),
            unknown -> this.getLogger().warning("requests.enabled-kinds names no request kind: " + unknown));
    }

    /** Reads the economy settings, keeping a default for each value out of range. */
    private VillagerEconomySettings economySettings() {
        final VillagerEconomySettings defaults = VillagerEconomySettings.DEFAULTS;
        int blocksPerDay = this.getConfig().getInt("mining.blocks-per-day", defaults.blocksPerDay());
        if (blocksPerDay < 1 || blocksPerDay > VillagerEconomySettings.MAXIMUM_BLOCKS_PER_DAY) {
            this.getLogger().warning("mining.blocks-per-day must be 1 to " + VillagerEconomySettings.MAXIMUM_BLOCKS_PER_DAY
                + ", not " + blocksPerDay + ". Using " + defaults.blocksPerDay() + ".");
            blocksPerDay = defaults.blocksPerDay();
        }
        final java.util.Map<String, Integer> caps = new java.util.LinkedHashMap<>();
        final org.bukkit.configuration.ConfigurationSection section = this.getConfig().getConfigurationSection("storage.caps");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (section.isInt(key) && section.getInt(key) >= 0) {
                    caps.put(key, section.getInt(key));
                } else {
                    this.getLogger().warning("storage.caps." + key + " must be a whole number of at least 0; its default stays.");
                }
            }
        }
        final int defaultCap = this.getConfig().getInt("storage.default-cap", defaults.caps().defaultCap());
        return new VillagerEconomySettings(blocksPerDay, defaults.caps().with(
            caps, defaultCap >= 0 ? java.util.Optional.of(defaultCap) : java.util.Optional.empty()
        ));
    }

    /**
     * Reads {@code conversations.max-minutes}, 1 to 30, the default kept for a value out of range.
     *
     * @return the longest a consumer's talk lasts from its start, in ticks
     */
    private long talkTicks() {
        final int minutes = this.getConfig().getInt("conversations.max-minutes", 10);
        if (minutes < 1 || minutes > 30) {
            this.getLogger().warning("conversations.max-minutes must be 1 to 30, not " + minutes + ". Using 10.");
            return VillagerEngagementRegistry.DEFAULT_TALK_TICKS;
        }
        return minutes * 1_200L;
    }

    /**
     * Reads {@code conversations.leaving-grace-ticks}, 20 to 1200, the default kept for a value out of range.
     *
     * @return how long a talk given notice still stands, in ticks
     */
    private long graceTicks() {
        final int ticks = this.getConfig().getInt("conversations.leaving-grace-ticks", (int) VillagerEngagementRegistry.DEFAULT_GRACE_TICKS);
        if (ticks < 20 || ticks > 1_200) {
            this.getLogger().warning("conversations.leaving-grace-ticks must be 20 to 1200, not " + ticks + ". Using "
                + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS + ".");
            return VillagerEngagementRegistry.DEFAULT_GRACE_TICKS;
        }
        return ticks;
    }

    /** Reads the behavior settings, keeping the default for a greeting length or targeting word out of range. */
    private VillagerBehaviorSettings behaviorSettings() {
        final VillagerBehaviorSettings defaults = VillagerBehaviorSettings.DEFAULTS;
        final int greetingTicks = this.getConfig().getInt("greetings.hold-ticks", defaults.greetingTicks());
        final boolean livestock = this.getConfig().getBoolean("livestock.enabled", defaults.livestockWork());
        final String targetingWord = this.getConfig().getString("residents.mob-targeting", "player");
        final MobTargeting targeting = VillagerBehaviorSettings.mobTargeting(targetingWord).orElseGet(() -> {
            this.getLogger().warning("residents.mob-targeting must be player or villager, not '" + targetingWord
                + "'. Using player.");
            return defaults.mobTargeting();
        });
        try {
            return new VillagerBehaviorSettings(greetingTicks, livestock, targeting);
        } catch (IllegalArgumentException outOfRange) {
            this.getLogger().warning(outOfRange.getMessage() + " Using " + defaults.greetingTicks() + ".");
            return new VillagerBehaviorSettings(defaults.greetingTicks(), livestock, targeting);
        }
    }
}
