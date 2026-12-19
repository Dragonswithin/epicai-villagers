package ai.epic.villagers;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorKind;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorPhysicalProfile;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.ActorCapabilitySet;
import ai.epic.core.api.capability.ActorReflexes;
import ai.epic.core.api.capability.ActorRespiration;
import ai.epic.core.api.capability.ActorThreatResponse;
import ai.epic.core.api.capability.ActorVitality;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.diagnostics.DiagnosticsService;
import ai.epic.core.api.diagnostics.OperatorService;
import ai.epic.core.api.economy.EconomyService;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.physics.PhysicsService;
import ai.epic.core.api.portal.PortalService;
import ai.epic.core.api.possession.PossessionService;
import ai.epic.core.api.state.StateService;
import ai.epic.core.api.trade.TradeService;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.runtime.VillagerNavigationOutcomes;
import ai.epic.villagers.runtime.VillagerWorkOutcomes;
import ai.epic.villagers.subject.VillagerOwnership;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * In-memory EpicAI-Core API double for Villagers unit tests.
 *
 * <p>Wires the per-service fakes ({@link FakeEvents}, {@link FakeActors}, {@link FakeMannequins},
 * {@link FakeNavigation}, {@link FakeControl}, {@link FakeCapabilities}, {@link FakePerception},
 * {@link FakeWorldActions}, {@link FakeInventory}, {@link FakeState}, {@link FakeSurvey}) behind one {@link EpicAiCoreApi} at
 * {@link ApiVersion#CURRENT}, offers a {@link VillagerNavigationOutcomes} and a
 * {@link VillagerWorkOutcomes} subscribed to the fake events, and builds the snapshots,
 * profiles, and positions tests register. Each fake records calls and exposes explicit state
 * transitions (complete a spawn, arrive or fail a route) so a test drives Core's asynchronous
 * lifecycles deterministically. Services Villagers does not use throw on any call. The fakes
 * honour the Core rules the production code relies on: one navigation request per actor,
 * derived actor ids, uninstalled skins, and ownership by owner namespace.</p>
 */
public final class VillagerCoreApiFixture {
    /** Default per-tick world identity used by location fixtures. */
    public static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");

    public final FakeEvents events = new FakeEvents();
    public final FakeActors actors = new FakeActors();
    public final FakeMannequins mannequins = new FakeMannequins(this.actors);
    public final FakeNavigation navigation = new FakeNavigation(this.events);
    public final FakeControl control = new FakeControl(this.events);
    public final FakeCapabilities capabilities = new FakeCapabilities();
    public final FakePerception perception = new FakePerception();
    public final FakeState state = new FakeState();
    public final FakeWorldActions worldActions = new FakeWorldActions(this.events);
    public final FakeInventory inventory = new FakeInventory(this.events);
    public final FakeSurvey survey = new FakeSurvey();

    private VillagerNavigationOutcomes outcomes;

    /** @return the navigation outcome tracker subscribed to this fixture's events, created once */
    public VillagerNavigationOutcomes outcomes() {
        if (this.outcomes == null) {
            this.outcomes = new VillagerNavigationOutcomes();
            this.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.NAVIGATION), this.outcomes::onEvent);
        }
        return this.outcomes;
    }

    private VillagerWorkOutcomes workOutcomes;

    /** @return the work outcome tracker subscribed to this fixture's events, created once */
    public VillagerWorkOutcomes workOutcomes() {
        if (this.workOutcomes == null) {
            this.workOutcomes = new VillagerWorkOutcomes();
            this.events.subscribe(
                VillagerOwnership.PLUGIN_KEY,
                Set.of(CoreEventKind.WORLD_ACTION, CoreEventKind.INVENTORY, CoreEventKind.CONTROL, CoreEventKind.EXCHANGE),
                this.workOutcomes::onEvent
            );
        }
        return this.workOutcomes;
    }

    /** @return the root API wired to the fakes */
    public EpicAiCoreApi api() {
        return new EpicAiCoreApi() {
            @Override public ApiVersion apiVersion() { return ApiVersion.CURRENT; }
            @Override public ActorService actors() { return VillagerCoreApiFixture.this.actors; }
            @Override public MannequinService mannequins() { return VillagerCoreApiFixture.this.mannequins; }
            @Override public StateService state() { return VillagerCoreApiFixture.this.state; }
            @Override public ControlService control() { return VillagerCoreApiFixture.this.control; }
            @Override public NavigationService navigation() { return VillagerCoreApiFixture.this.navigation; }
            @Override public PortalService portals() { return unsupported(PortalService.class); }
            @Override public PerceptionService perception() { return VillagerCoreApiFixture.this.perception; }
            @Override public InventoryService inventory() { return VillagerCoreApiFixture.this.inventory; }
            @Override public TradeService trades() { return unsupported(TradeService.class); }
            @Override public WorldActionService worldActions() { return VillagerCoreApiFixture.this.worldActions; }
            @Override public WorldSurveyService survey() { return VillagerCoreApiFixture.this.survey; }
            @Override public ai.epic.core.api.world.NaturalSpawnService naturalSpawns() { return unsupported(ai.epic.core.api.world.NaturalSpawnService.class); }
            @Override public EventService events() { return VillagerCoreApiFixture.this.events; }
            @Override public CapabilityService capabilities() { return VillagerCoreApiFixture.this.capabilities; }
            @Override public DiagnosticsService diagnostics() { return unsupported(DiagnosticsService.class); }
            @Override public OperatorService operator() { return unsupported(OperatorService.class); }
            @Override public PhysicsService physics() { return unsupported(PhysicsService.class); }
            @Override public PossessionService possession() { return unsupported(PossessionService.class); }
            @Override public EconomyService economy() { return unsupported(EconomyService.class); }
            @Override public ai.epic.core.api.world.WorldIdentityService worlds() { return unsupported(ai.epic.core.api.world.WorldIdentityService.class); }
        };
    }

    /**
     * Builds a bound actor snapshot.
     *
     * @param actorId actor identity
     * @param ownerKey owner key
     * @param position position, possibly null
     * @param bound whether a live body exists
     * @param entityId Paper entity UUID the provider key carries
     * @return the snapshot
     */
    public static ActorSnapshot snapshot(
        final ActorId actorId,
        final OwnerKey ownerKey,
        final WorldPosition position,
        final boolean bound,
        final UUID entityId
    ) {
        return snapshot(
            actorId, ownerKey, position, bound, entityId,
            bound ? ActorLifecycleState.ACTIVE : ActorLifecycleState.UNBOUND,
            ActorChunkResidencyPolicy.CORE_TICKETS
        );
    }

    /** Builds a snapshot with an explicit lifecycle and residency policy. */
    public static ActorSnapshot snapshot(
        final ActorId actorId,
        final OwnerKey ownerKey,
        final WorldPosition position,
        final boolean bound,
        final UUID entityId,
        final ActorLifecycleState lifecycle,
        final ActorChunkResidencyPolicy policy
    ) {
        return new ActorSnapshot(
            actorId,
            ActorKind.MANNEQUIN,
            new ActorProviderKey("paper-mannequin", entityId.toString()),
            ownerKey,
            Set.of(),
            lifecycle,
            profile(),
            new ActorCapabilitySet(EnumSet.of(
                ActorCapability.LOCAL_NAVIGATION,
                ActorCapability.PHYSICAL_STATE,
                ActorCapability.INVENTORY
            )),
            policy,
            Optional.ofNullable(position),
            bound,
            Instant.now()
        );
    }

    /** @return a player-compatible physical profile */
    public static ActorPhysicalProfile profile() {
        return new ActorPhysicalProfile(
            1, 0.6D, 1.8D, 1.5D, 1.62D, 0.6D, 0.1D, 0.13D, 0.02D, 0.026D, 0.003D, 0.42D, 3.0D,
            true,
            new ActorCapabilitySet(EnumSet.of(
                ActorCapability.LOCAL_NAVIGATION,
                ActorCapability.PHYSICAL_STATE,
                ActorCapability.INVENTORY
            )),
            ActorRespiration.AIR_BREATHING,
            ActorVitality.PRESERVED,
            ActorReflexes.ALL, ActorThreatResponse.DEFAULT
        );
    }

    /** @return a block-centre position in the fixture world */
    public static WorldPosition position(final double x, final double y, final double z) {
        return new WorldPosition(WORLD_ID, "minecraft:overworld", x, y, z, 0.0F, 0.0F);
    }

    static <T> ApiResult<T> failure(
        final ApiOutcome outcome,
        final String code,
        final String message
    ) {
        return ApiResult.failure(outcome, code, message);
    }

    @SuppressWarnings("unchecked")
    static <T> T unsupported(final Class<T> type) {
        return (T) Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[]{type},
            (proxy, method, arguments) -> {
                throw new UnsupportedOperationException(type.getSimpleName() + "." + method.getName());
            }
        );
    }
}
