package ai.epic.villagers.tools;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerPolicyReservation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.command.VillagerOperatorCommand;
import ai.epic.villagers.defence.VillagerHostilityLedger;
import ai.epic.villagers.defence.VillagerHostilityStore;
import ai.epic.villagers.defence.VillagerKnownPlayers;
import ai.epic.villagers.defence.VillagerVillageDefence;
import ai.epic.villagers.population.VillagerForgottenVillages;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerParkingFixtures;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerReplacementFixtures;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentObserver;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentProvisioner;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerWait;
import ai.epic.villagers.runtime.VillagerActivityLogger;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerPassStatus;
import ai.epic.villagers.runtime.VillagerRelocations;
import ai.epic.villagers.runtime.VillagerResidentCapture;
import ai.epic.villagers.runtime.VillagerResidentView;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.service.VillagerResidentProfiles;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerVillageForget;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.command.CommandSender;

/**
 * Test support for the AI tools of the villages: the plugin's real owners of residents, replacements, parking, forgotten
 * villages and hostility over a test database, the real {@link VillagerOperatorCommand} over the same owners, so that a test
 * can compare what a tool answers with what an operator reads, and a {@link Runtime} double for the running behaviours, whose
 * own reads are tested in {@code ai.epic.villagers.runtime.VillagerOwnerReadsTest}.
 *
 * <p>Nobody can leave a forgotten village until {@link #look} has shown the real {@link VillagerRelocations} who stands
 * where, as after a server start.</p>
 *
 * <p>{@link #answer}, {@link #plan}, {@link #apply} and {@link #agree} run an operation as {@link ToolSocket} would for a
 * caller with full access, checks and JSON included, so numbers come back as {@code Long}. Not thread-safe; every lane runs
 * on the test's thread.</p>
 */
final class VillageToolsFixture {
    /** The tools' time now, in milliseconds since the epoch. The coordinator's own clock stands at 1. */
    static final long NOW = 30_000L;
    /** The logger of every owner and of the changes. */
    static final String LOG = "village-tools-test";

    final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    final VillagerWorldFixture world = new VillagerWorldFixture();
    final Runtime runtime = new Runtime();
    final Map<String, String> names = new HashMap<>();
    final List<VillagerResident> bedless = new ArrayList<>();
    /** The players this server has cached, by name. */
    final Map<String, UUID> players = new HashMap<>();
    /** The traders away on a trip. */
    final Set<ActorId> onTrips = new HashSet<>();
    final VillagerDatabase database;
    final VillagerResidentRoster roster;
    final VillagerReplacementCoordinator replacements;
    final VillagerResidentParking parking;
    final VillagerForgottenVillages forgotten;
    final VillagerRelocations roads;
    final VillagerHostilityLedger hostility;
    final VillagerHostilityStore hostilityFile;
    final VillagerActivityLogger activityLog;
    final VillageToolOwners owners;
    final ToolCatalog catalog;
    /** Whether the plugin's runtime is there at all. */
    boolean running = true;
    /** Whether the residents' world is loaded. */
    boolean worldLoaded = true;
    private final VillagerResidentProfiles profiles;
    private final VillagerOperatorCommand command;
    private final ToolPlans plans;

    /**
     * @param database the test database
     * @param folder an empty folder for the owners' own files
     * @throws IOException when an owner cannot load
     */
    VillageToolsFixture(final VillagerDatabase database, final Path folder) throws IOException {
        final Logger logger = Logger.getLogger(LOG);
        this.database = database;
        this.roster = VillagerResidentRoster.load(database);
        this.profiles = new VillagerResidentProfiles(this.roster);
        this.replacements = VillagerReplacementFixtures.coordinator(this.core, this.roster, database, this::world, VillagerResidentObserver.NONE);
        this.parking = VillagerResidentParking.load(folder.resolve(VillagerResidentParking.FILE_NAME), this.core.actors, this.core.mannequins,
            this.core.inventory, this.core.state, this.roster, new VillagerResidentProvisioner(this.core.mannequins, this.core.actors,
                VillagerResidentPresentation.withoutSkins()), this::world, logger);
        this.forgotten = new VillagerForgottenVillages(new VillagerVillageForget(database), this::villageOf, this.core.actors, this.roster,
            this.replacements, () -> Instant.EPOCH, logger);
        this.roads = new VillagerRelocations(database, this.core.actors, this.core.navigation, new VillagerEngagementRegistry(), this.roster,
            () -> this.onTrips, (village, worldId, capture) -> Optional.empty(), logger);
        this.roads.forgotten(this.forgotten::forgotten);
        this.forgotten.relocator(this.roads);
        this.hostilityFile = new VillagerHostilityStore(folder.resolve(VillagerHostilityStore.FILE_NAME));
        this.hostility = this.hostilityFile.load();
        final VillagerVillageDefence defence = new VillagerVillageDefence(this.hostility, this.hostilityFile,
            new VillagerKnownPlayers(name -> Optional.ofNullable(this.players.get(name)), this::playerName), logger);
        this.activityLog = new VillagerActivityLogger(logger, false);
        this.activityLog.keepChoiceIn(database);
        this.owners = new VillageToolOwners("9.9", new ApiVersion(3, 53), database, this.roster, this.profiles, this.replacements,
            this.parking, this.forgotten, defence, () -> List.copyOf(this.bedless), key -> Optional.ofNullable(this.names.get(key)),
            this::world, () -> this.running ? Optional.of(this.runtime) : Optional.empty(), this.activityLog, () -> NOW);
        this.catalog = VillageTools.catalog(this.owners);
        this.plans = new ToolPlans(Duration.ofMinutes(1L), logger);
        this.command = new VillagerOperatorCommand(this.replacements, this.roster, VillagerLabelPreferences.load(folder.resolve("labels.yml")),
            false, () -> { }, this.core.actors, this.core.mannequins, this.core.inventory, this.parking, List::of,
            defence, actor -> this.runtime.state(actor).wishes(), Map::of, List::of,
            (actor, on) -> Optional.empty(), (one, other) -> "", (player, seconds) -> { }, (player, stage) -> "", (player, at) -> List.of(),
            (player, at) -> List.of(), (player, arguments) -> List.of(), this.activityLog);
        this.command.villageForget(arguments -> "list".equals(arguments[1]) ? this.forgotten.listing()
            : "restore".equals(arguments[1]) ? this.forgotten.restore(arguments[2])
            : arguments.length == 2 ? this.forgotten.preview(arguments[1]) : this.forgotten.confirm(arguments[1], arguments[2]));
    }

    private org.bukkit.World world(final UUID id) {
        return this.worldLoaded && id.equals(this.world.worldId()) ? this.world.world() : null;
    }

    private Optional<String> playerName(final UUID id) {
        return this.players.entrySet().stream().filter(player -> player.getValue().equals(id)).map(Map.Entry::getKey).findFirst();
    }

    private Optional<String> villageOf(final String bedSlotKey) {
        return this.profiles.all().stream().filter(profile -> profile.bedSlotKey().equals(bedSlotKey))
            .map(profile -> profile.villageKey()).findFirst();
    }

    /** Records a resident at a bed on the line z=0, with a body Core reports. */
    VillagerResident resident(final int bedX, final String role, final String name) throws IOException {
        final VillagerResident resident = new VillagerResident(
            new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, role, "male"), UUID.randomUUID(), name,
            "guard".equals(role) ? VillagerScheduleKind.DAY_GUARD : VillagerScheduleKind.STANDARD, 1_000L);
        this.roster.put(resident);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(resident.actorId(), resident.owner().ownerKey(),
            VillagerCoreApiFixture.position(bedX + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()));
        return resident;
    }

    /** @return the ID of the village a recorded resident lives in */
    String village(final VillagerResident resident) {
        return this.villageOf(resident.bedSlotKey()).orElseThrow();
    }

    /** Keeps a resident's bed under its village's key in the database, as the roster's pass does. */
    void keepVillageKey(final VillagerResident resident) throws IOException {
        final String village = this.village(resident);
        this.database.write(connection -> {
            try (var insert = connection.prepareStatement("INSERT OR REPLACE INTO village_keys VALUES(?,?)")) {
                insert.setString(1, resident.bedSlotKey());
                insert.setString(2, village);
                insert.executeUpdate();
            }
        });
    }

    /** Sees every resident with a body, as a complete pass does, so that others can be sent to the villages they stand in. */
    void look() {
        this.roads.seen(new VillagerResidentCapture(this.roster.all().stream()
            .flatMap(resident -> this.core.actors.byOwnerKey(resident.owner().ownerKey()).value().stream().map(body -> new VillagerResidentView(
                resident, body, this.world.world(), this.world.location(resident.owner().bedX() + 0.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE,
                false, this.village(resident), this.world.location(resident.owner().bedX(), 64.0D, 0.0D)))).toList(), true, 1L));
    }

    /** Lets a resident owe a player something. */
    void owes(final VillagerResident resident, final UUID player, final String item, final int amount) throws IOException {
        this.database.write(connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO obligations VALUES(?,?,?,?,?,'OWED','','','HELD','',0,0,0,0)")) {
                insert.setString(1, UUID.randomUUID().toString());
                insert.setString(2, resident.identityId().toString());
                insert.setString(3, player.toString());
                insert.setString(4, item);
                insert.setInt(5, amount);
                insert.executeUpdate();
            }
        });
    }

    /** Kills a resident as Core's death event does: its actor goes, and a replacement is owed after the cooldown. */
    void died(final VillagerResident resident) {
        org.junit.jupiter.api.Assertions.assertTrue(this.replacements.recordDeath(resident.actorId(), "mob_attack").orElseThrow().accepted());
    }

    /** Parks everyone and unparks them again; Core refuses this resident once, at the tools' time {@link #NOW}. */
    void notBroughtBack(final VillagerResident resident, final String code) throws IOException {
        VillagerParkingFixtures.unparkWithout(this.core, this.parking, resident, code, () -> NOW);
        org.junit.jupiter.api.Assertions.assertTrue(this.parking.active());
    }

    /**
     * Runs an operation that reads.
     *
     * @param operation its name
     * @param input names and values in turn, whole numbers as {@code long}
     * @return the answer as a caller reads it
     */
    Map<String, Object> answer(final String operation, final Object... input) throws Exception {
        return read(this.call(operation, input).read());
    }

    /** Asks for a change, with the input as for {@link #answer}, and gives the plan. Nothing is changed yet. */
    Map<String, Object> plan(final String operation, final Object... input) throws Exception {
        return read(this.plans.propose(this.call(operation, input)));
    }

    /** Applies a plan of {@link #plan}, repeating the call it was made for, and gives what was changed. */
    Map<String, Object> apply(final Map<String, Object> plan, final String operation, final Object... input) throws Exception {
        return read(this.plans.apply((String) plan.get("plan"), this.call(operation, input), false));
    }

    /** Applies a plan as {@link #apply}, with the second agreement that a change needs which nothing can undo. */
    Map<String, Object> agree(final Map<String, Object> plan, final String operation, final Object... input) throws Exception {
        return read(this.plans.apply((String) plan.get("plan"), this.call(operation, input), true));
    }

    private ToolCatalog.Call call(final String operation, final Object... input) throws ToolFailure {
        return this.catalog.prepare(operation, ToolJson.object(input), ToolAccess.FULL);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(final Map<String, Object> answer) {
        return (Map<String, Object>) ToolJson.read(ToolJson.write(answer));
    }

    /** Runs a read that must be refused, or a change whose input must be, and gives the refusal. */
    ToolFailure refusal(final String operation, final Object... input) {
        return org.junit.jupiter.api.Assertions.assertThrows(ToolFailure.class, () -> this.answer(operation, input));
    }

    /** Types {@code /epicaivillagers} with these arguments in the console and gives the lines it prints. */
    List<String> command(final String... arguments) {
        final List<String> printed = new ArrayList<>();
        this.command.onCommand(console(printed), null, "epicaivillagers", arguments);
        return printed;
    }

    /** @return every first word that {@code /epicaivillagers} offers an operator to complete */
    List<String> offered() {
        return this.command.onTabComplete(console(new ArrayList<>()), null, "epicaivillagers", new String[] {""});
    }

    private static CommandSender console(final List<String> printed) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(), new Class<?>[] {CommandSender.class},
            (proxy, method, given) -> switch (method.getName()) {
                case "hasPermission" -> true;
                case "sendMessage" -> {
                    printed.add((String) given[0]);
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> part(final Map<String, Object> answer, final String name) {
        return (Map<String, Object>) answer.get(name);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(final Map<String, Object> answer, final String name) {
        return (List<Map<String, Object>>) answer.get(name);
    }

    @SuppressWarnings("unchecked")
    static List<String> texts(final Map<String, Object> answer, final String name) {
        return (List<String>) answer.get(name);
    }

    /** The running behaviours as a test sets them; a resident it was not told of has no body anyone read. */
    static final class Runtime implements VillagerRuntimeReads {
        final Set<UUID> onTheRoad = new HashSet<>();
        final Map<String, Sight> sights = new TreeMap<>();
        final Map<String, VillageWork> work = new HashMap<>();
        private final Map<ActorId, ResidentState> residents = new HashMap<>();
        VillagerPassStatus passes = passes(OptionalLong.of(3L), OptionalLong.of(3L), OptionalLong.empty(), 0L);
        boolean resting;

        /** A pass report with the given ages in ticks. */
        static VillagerPassStatus passes(final OptionalLong began, final OptionalLong completed, final OptionalLong idle, final long failed) {
            final Map<String, Integer> driven = new LinkedHashMap<>();
            driven.put("repairs", 1);
            driven.put("field work", 2);
            return new VillagerPassStatus(began, completed, idle, failed, true, "7 lines passed", 3, true,
                new TreeMap<>(Map.of("active", 2, "sleeping", 1)), new TreeMap<>(Map.of("mason standard", 1)), 1, driven, 4, 5, 6, 7);
        }

        /** Lets a resident do field work with a body, a need and one wait. */
        void works(final VillagerResident resident) {
            final var position = VillagerCoreApiFixture.position(resident.owner().bedX() + 0.5D, 64.0D, -3.5D);
            final var activity = new VillagerResidentActivity(resident.actorId(), resident.identityId(), ActorLifecycleState.ACTIVE, true,
                Optional.of(new UUID(0L, 7L)), Optional.of(position), VillagerDailyPhase.ACTIVE, false, VillagerOccupation.WORKING, Optional.empty(),
                false, Optional.empty(), 1L);
            this.residents.put(resident.actorId(), new ResidentState(new Doing(ApiResult.success(activity), Optional.of("field work")),
                ApiResult.success(new VillagerResidentPolicyActivity(resident.actorId(), resident.identityId(), new UUID(0L, 7L), 1L,
                    List.of(new VillagerPolicyReservation("field work", Optional.of(position))))),
                ApiResult.success(List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
                    List.of(new ItemKey("minecraft:stone_hoe"), new ItemKey("minecraft:wooden_hoe")), 1, 0, "a farmer needs a hoe"))),
                Optional.of(Map.of(new ItemKey("minecraft:bread"), 2, new ItemKey("minecraft:dirt"), 9)),
                Map.of(new ItemKey("minecraft:dirt"), 4), OptionalInt.of(17),
                List.of(new VillagerWait("By its role a farmer needs a hoe.", "it carries 0 of 1 (any hoe)", "it gets 1 more: any hoe"))));
        }

        /** Lets a resident do as {@link #works} says, but with nothing that holds it. */
        void worksFreely(final VillagerResident resident) {
            this.works(resident);
            this.residents.computeIfPresent(resident.actorId(), (actor, state) -> new ResidentState(state.doing(), state.intentions(),
                state.wishes(), state.carried(), state.setAside(), state.food(), List.of()));
        }

        ResidentState state(final ActorId actorId) {
            return this.residents.getOrDefault(actorId, new ResidentState(
                new Doing(unread("resident_not_observed", "The resident has no live body in a loaded world."), Optional.empty()),
                unread("resident_not_observed", "No body."), unread("resident_not_observed", "No body."), Optional.empty(), Map.of(),
                OptionalInt.empty(),
                List.of(new VillagerWait("A resident needs a living body in a loaded world.", "resident_not_observed", "Core reports its body again"))));
        }

        private static <T> ApiResult<T> unread(final String code, final String message) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, code, message);
        }

        @Override
        public VillagerPassStatus passes() {
            return this.passes;
        }

        @Override
        public boolean resting() {
            return this.resting;
        }

        @Override
        public boolean relocating(final UUID identityId) {
            return this.onTheRoad.contains(identityId);
        }

        @Override
        public Map<String, Sight> villages() {
            return this.sights;
        }

        @Override
        public Optional<VillageWork> village(final String villageKey) {
            return Optional.ofNullable(this.work.get(villageKey));
        }

        @Override
        public Map<ActorId, Doing> doing(final Collection<ActorId> asked) {
            final Map<ActorId, Doing> doing = new LinkedHashMap<>();
            asked.forEach(actorId -> doing.put(actorId, this.state(actorId).doing()));
            return doing;
        }

        @Override
        public ResidentState resident(final VillagerResident resident) {
            return this.state(resident.actorId());
        }
    }
}
