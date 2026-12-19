package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.ExchangeState;
import ai.epic.core.api.trade.ExchangeStatus;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestPlace;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRequestRunner}: each request kind becomes the Core work it names
 * (a follow request on the player, a walk to the player or a resolved place, a directed look, one
 * exchange with the resident walking, a directed fight, a defender's follow and its fight at a
 * hostile mob near the player); nothing starts while Core's reflexes have the resident; a body Core
 * reports busy is waited for, then the request ends resident_busy; each bound
 * ends a request with its code and stops its Core work; a stop waits for an exchange Core is
 * settling; and a go-to standing still with no end from Core reads Core's status (a route still
 * planning waits, one still executing near its goal counts as arrived, an end Core recorded is taken,
 * and one that carries the resident back out of its goal's reach is stopped there as arrived);
 * a go-to Core fails first ends with Core's code and a warning naming it; a lead stops for a player
 * behind it, walks on when the player catches up, and ends player_left_behind after one stop waits too long.
 */
final class VillagerRequestRunnerTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey OAK_LOG = new ItemKey("minecraft:oak_log");
    private static final ItemKey STICK = new ItemKey("minecraft:stick");
    private static final ItemKey OAK_SAPLING = new ItemKey("minecraft:oak_sapling");
    private static final ItemKey PLANKS = new ItemKey("minecraft:oak_planks");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final UUID player = UUID.randomUUID();
    private final Map<UUID, Location> online = new HashMap<>();
    private final Set<UUID> living = new HashSet<>();
    private final FakeTrades trades = new FakeTrades();
    /** The chest work of the last store sale set up. */
    private VillagerStoreErrands saleErrands;
    private final VillagerRequestRegistry registry = new VillagerRequestRegistry(Logger.getLogger("test"));
    private final VillagerRequestAuthorityFixture authority;
    private final List<VillagerRequestStatus> ended = new ArrayList<>();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observed, x, y, z) -> new Location(observed, x, y, z)
    );
    private final VillagerRequestRunner runner = new VillagerRequestRunner(
        this.registry, this.core.navigation, this.core.outcomes(), this.trades, this.core.workOutcomes(), this.core.control,
        this.core.perception, new VillagerRequestPlaces(this.catalog, (kind, observed, x, y, z) -> new Location(observed, x, y, z + 1)),
        id -> Optional.ofNullable(this.online.get(id)), this.living::contains, Logger.getLogger("test")
    );

    /** The wall clock the ledger reads, in milliseconds. */
    private long millis = 1_000_000L;
    private final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> this.millis,
        Logger.getLogger("test"));

    VillagerRequestRunnerTest() {
        this.authority=new VillagerRequestAuthorityFixture(this.registry,this.runner);
        // Ground under the residents: a walk to one goes to its grounded stance (VillagerBodyStance).
        this.world.floor(63, -40, 80);
        this.registry.subscribe(this.ended::add);
        this.online.put(this.player, this.world.location(14.0D, 64.0D, 0.5D));
        this.ledger.live(id -> this.registry.live(id).isPresent());
        this.runner.obligations(this.ledger, identity -> this.core.inventory.snapshot(this.baker.actorId()).value()
            .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts));
    }

    /** @return what the baker owes the player now */
    private Map<ItemKey, Integer> owed() {
        return this.ledger.owedTo(this.baker.resident().identityId(), Optional.of(this.player));
    }

    /** @return what the baker owes its village's store now */
    private Map<ItemKey, Integer> owedToStore() {
        return this.ledger.owedTo(this.baker.resident().identityId(), Optional.empty());
    }

    /** Completes the newest exchange, as Core's event reports it. */
    private ExchangeRequest completeLastExchange() {
        final ExchangeRequest exchange = this.trades.requests.getLast();
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), exchange.requestId().value().toString(), "exchange_completed");
        return exchange;
    }

    @Test
    void aFollowIsOneCoreFollowOnThePlayerUntilCancelled() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Follow(), 200);

        this.pass(1L);

        final NavigationRequest follow = this.core.navigation.submissions.getFirst();
        assertEquals(this.player, follow.follow().orElseThrow().entityId());
        assertEquals("following", this.status(id).outcomeCode());
        assertEquals(VillagerRequestState.RUNNING, this.status(id).state());

        final VillagerRequestStatus cancelled = this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 2L).orElseThrow();
        assertEquals(VillagerRequestState.CANCELLED, cancelled.state());
        assertEquals(1, this.core.navigation.cancelled.size());
        assertTrue(this.registry.activeActorIds().isEmpty());
        assertEquals(List.of(cancelled), this.ended);
    }

    @Test
    void aFollowEndsWhenThePlayerLeavesAndAnyRequestExpiresOnItsOwn() {
        final VillagerRequestId lost = this.accept(new VillagerRequestAction.Follow(), 200);
        this.online.clear();
        this.pass(1L);
        assertEquals("player_lost", this.status(lost).outcomeCode());
        assertEquals(VillagerRequestState.FAILED, this.status(lost).state());

        this.online.put(this.player, this.world.location(14.0D, 64.0D, 0.5D));
        final VillagerRequestId timed = this.accept(new VillagerRequestAction.Follow(), 5);
        this.pass(1L);
        this.pass(5L);
        assertEquals(VillagerRequestState.EXPIRED, this.status(timed).state());
        assertEquals(1, this.core.navigation.cancelled.size());
    }

    @Test
    void aReplacedCharacterAnEndedDayAnAlarmOrACallToDutyEndsTheRequest() {
        final VillagerRequestId replaced = this.authority.accept(new VillagerResidentRequest(
            MINDS, this.baker.actorId(), UUID.randomUUID(), this.player, new VillagerRequestAction.Stay(), 200), 0L).requestId();
        this.pass(1L);
        assertEquals("character_replaced", this.status(replaced).outcomeCode());

        // Its walk home does not end it ("Anything while awake"); its night does.
        final VillagerRequestId evening = this.accept(new VillagerRequestAction.Stay(), 200);
        this.runner.tick(2L, VillagerResidentViews.capture(2L, this.baker(VillagerDailyPhase.RETURNING_HOME, false)), Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isPresent(), "goes on through its walk home");
        this.runner.tick(3L, VillagerResidentViews.capture(3L, this.baker(VillagerDailyPhase.SLEEPING, false)), Set.of(), Set.of());
        assertEquals("day_over", this.status(evening).outcomeCode());

        // a bedless guest ends its request at its night too.
        final VillagerRequestId guest = this.accept(new VillagerRequestAction.Stay(), 200);
        this.runner.tick(4L, VillagerResidentViews.capture(4L, this.baker(VillagerDailyPhase.SLEEPING, false)), Set.of(), Set.of());
        assertEquals("day_over", this.status(guest).outcomeCode(), "a bedless guest ends at its night too");
        this.runner.tick(5L, VillagerResidentViews.capture(5L, this.baker(VillagerDailyPhase.SLEEPING, false)), Set.of(), Set.of());
        assertEquals("day_over", this.status(guest).outcomeCode());

        final VillagerRequestId called = this.accept(new VillagerRequestAction.Stay(), 200);
        this.runner.tick(3L, VillagerResidentViews.capture(3L, this.baker(VillagerDailyPhase.ACTIVE, true)), Set.of(), Set.of());
        assertEquals("called_to_duty", this.status(called).outcomeCode());

        final VillagerRequestId alarmed = this.accept(new VillagerRequestAction.Stay(), 200);
        this.runner.tick(4L, VillagerResidentViews.capture(4L, this.baker), Set.of("village-a"), Set.of());
        assertEquals("village_alarmed", this.status(alarmed).outcomeCode());
    }

    @Test
    void aGuardHiredToGuardIsNotCalledAwayByItsOwnWatch() {
        // Minds, as director, 2026-11-15, Tessa: a guard's whole active day is its watch.
        final VillagerResidentView guard = VillagerResidentViews.view(this.world, 16, "guard", ai.epic.villagers.api.VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        final VillagerRequestId hired = this.authority.accept(new VillagerResidentRequest(MINDS, guard.actorId(), guard.resident().identityId(),
            this.player, new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.GUARD, List.of(),
                List.of(new ExchangeLine(EMERALD, 2))), 2_400), 0L).requestId();
        this.runner.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of(), Set.of());
        assertNotEquals("called_to_duty", this.status(hired).outcomeCode());
        assertFalse(this.status(hired).state().terminal(), "its watch is its work");
    }

    @Test
    void comeHereWalksBesideThePlayerAndCompletesOnArrival() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.ComeHere(), 200);

        this.pass(1L);
        final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        assertTrue(this.core.navigation.requests.get(walk).follow().isEmpty());
        assertEquals(14.0D, this.core.navigation.requests.get(walk).target().x());
        assertEquals("walking", this.status(id).outcomeCode());

        this.core.navigation.arrive(walk);
        this.pass(2L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("arrived", this.status(id).outcomeCode());
    }

    @Test
    void goToWalksToTheNearestFeatureAndFailsAnUnknownPlace() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 0, 64, 0)
        ), 0L);
        final VillagerRequestId bell = this.accept(
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)), 200
        );
        this.pass(1L);
        final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        assertEquals(0.0D, this.core.navigation.requests.get(walk).target().x(), 1.0D);
        this.core.navigation.arrive(walk);
        this.pass(2L);
        assertEquals("arrived", this.status(bell).outcomeCode());

        final VillagerRequestId stranger = this.accept(
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Resident(UUID.randomUUID())), 200
        );
        this.pass(3L);
        assertEquals("place_unknown", this.status(stranger).outcomeCode());
    }

    @Test
    void aLeadStopsForAPlayerBehindWalksOnWhenItCatchesUpAndEndsWhenLeftBehind() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 40, 64, 0)
        ), 0L);
        final VillagerRequestAction.Lead toTheWell = new VillagerRequestAction.Lead(
            new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL));
        final VillagerRequestId led = this.accept(toTheWell, 6000);
        this.pass(1L);
        assertEquals(1, this.core.navigation.requestsFor(this.baker.actorId()).size());
        assertEquals("walking", this.status(led).outcomeCode());

        this.online.put(this.player, this.world.location(30.0D, 64.0D, 0.5D));
        this.pass(2L);
        assertEquals("waiting_for_player", this.status(led).outcomeCode());
        assertEquals(1, this.core.navigation.cancelled.size(), "it stops for the player behind it");
        this.pass(3L);
        assertEquals(1, this.core.navigation.requestsFor(this.baker.actorId()).size(), "and stands while the player is behind");

        this.online.put(this.player, this.world.location(12.0D, 64.0D, 0.5D));
        this.pass(4L);
        assertEquals(2, this.core.navigation.requestsFor(this.baker.actorId()).size(), "caught up, it walks on");
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getLast());
        this.pass(5L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(led).state());
        assertEquals("arrived", this.status(led).outcomeCode());

        final VillagerRequestId behind = this.accept(toTheWell, 6000);
        this.pass(10L);
        this.online.put(this.player, this.world.location(30.0D, 64.0D, 0.5D));
        this.pass(11L);
        this.pass(11L + VillagerLeadPace.BEHIND_TICKS - 1L);
        assertEquals(VillagerRequestState.RUNNING, this.status(behind).state());
        this.pass(11L + VillagerLeadPace.BEHIND_TICKS);
        assertEquals(VillagerRequestState.FAILED, this.status(behind).state());
        assertEquals("player_left_behind", this.status(behind).outcomeCode());

        final VillagerRequestId lost = this.accept(toTheWell, 6000);
        this.online.put(this.player, this.world.location(80.0D, 64.0D, 0.5D));
        this.pass(700L);
        assertEquals("player_lost", this.status(lost).outcomeCode(), "beyond the leash at once");
    }

    @Test
    void aLeadToAResidentThatWalkedOnGoesOnToWhereItStandsNow() {
        // Live 2026-11-15: a lead to Ivy took the place she stood when it began; she had walked on by the time it arrived.
        final VillagerResidentView ivy = VillagerResidentViews.view(
            this.world, 20, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerRequestId led = this.accept(new VillagerRequestAction.Lead(
            new VillagerRequestPlace.Resident(ivy.resident().identityId())), 6000);
        this.runner.tick(1L, VillagerResidentViews.capture(1L, this.baker, ivy), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.requestsFor(this.baker.actorId()).size());
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getFirst());
        final Location walkedOn = ivy.position().clone();
        walkedOn.setX(walkedOn.getX() + 20.0D);
        final VillagerResidentView moved = new VillagerResidentView(ivy.resident(), ivy.snapshot(), ivy.world(), walkedOn,
            VillagerDailyPhase.ACTIVE, false, ivy.villageKey(), ivy.villageCenter());
        this.runner.tick(2L, VillagerResidentViews.capture(2L, this.baker, moved), Set.of(), Set.of());
        assertEquals(VillagerRequestState.RUNNING, this.status(led).state(), "Ivy walked on, so the lead does");
        this.runner.tick(3L, VillagerResidentViews.capture(3L, this.baker, moved), Set.of(), Set.of());
        assertEquals(2, this.core.navigation.requestsFor(this.baker.actorId()).size());
        assertEquals(walkedOn.getX(), this.core.navigation.requestsFor(this.baker.actorId()).getLast() == null ? 0.0D
            : this.core.navigation.requests.get(this.core.navigation.requestsFor(this.baker.actorId()).getLast()).target().x(), 1.0D);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getLast());
        this.runner.tick(4L, VillagerResidentViews.capture(4L, this.baker, moved), Set.of(), Set.of());
        assertEquals(VillagerRequestState.COMPLETED, this.status(led).state());
    }

    @Test
    void aLeadAimsAtTheGroundedStanceOfTheOneItLeadsToAndAimsAgainWhenThatOneMoves() {
        // Live 2026-11-15, 20:26:53: Neil's lead to Paige aimed at her live point in mid-air and failed at once.
        final VillagerResidentView paige = VillagerResidentViews.view(
            this.world, 20, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final Location midJump = paige.position().clone();
        midJump.setY(65.9D);
        final VillagerResidentView jumping = new VillagerResidentView(paige.resident(), paige.snapshot(), paige.world(), midJump,
            VillagerDailyPhase.ACTIVE, false, paige.villageKey(), paige.villageCenter());
        this.accept(new VillagerRequestAction.Lead(new VillagerRequestPlace.Resident(paige.resident().identityId())), 6000);
        this.runner.tick(1L, VillagerResidentViews.capture(1L, this.baker, jumping), Set.of(), Set.of());
        final NavigationRequestId first = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        assertEquals(64.0D, this.core.navigation.requests.get(first).target().y(), "her floor, not her point in mid-jump");

        final Location walked = paige.position().clone();
        walked.setX(walked.getX() + 5.0D);
        final VillagerResidentView moved = new VillagerResidentView(paige.resident(), paige.snapshot(), paige.world(), walked,
            VillagerDailyPhase.ACTIVE, false, paige.villageKey(), paige.villageCenter());
        this.runner.tick(2L, VillagerResidentViews.capture(2L, this.baker, moved), Set.of(), Set.of());
        assertTrue(this.core.navigation.cancelled.contains(first), "she moved more than a few blocks: the walk is aimed again");
        this.runner.tick(3L, VillagerResidentViews.capture(3L, this.baker, moved), Set.of(), Set.of());
        assertEquals(Math.floor(walked.getX()) + 0.5D,
            this.core.navigation.requests.get(this.core.navigation.requestsFor(this.baker.actorId()).getLast()).target().x());
    }

    @Test
    void aGoToStandingStillWithNoEndFromCoreReadsCoresStatus() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 8, 64, 0)
        ), 0L);
        final VillagerRequestId near = this.accept(
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)), 6000
        );
        this.pass(1L);
        final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        this.core.navigation.states.put(walk, ai.epic.core.api.navigation.NavigationState.PLANNING);
        this.pass(2L);
        this.pass(2L + VillagerRequestWalks.STALL_TICKS);
        assertEquals(VillagerRequestState.RUNNING, this.status(near).state(), "a route waiting for its plan is not stalled");

        this.core.navigation.states.put(walk, ai.epic.core.api.navigation.NavigationState.MOVING);
        this.pass(3L + VillagerRequestWalks.STALL_TICKS);
        assertEquals(VillagerRequestState.COMPLETED, this.status(near).state());
        assertEquals("arrived", this.status(near).outcomeCode());
        assertEquals(List.of(walk), this.core.navigation.cancelled);

        final VillagerRequestId missed = this.accept(
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)), 6000
        );
        this.pass(1_000L);
        final NavigationRequestId second = this.core.navigation.requestsFor(this.baker.actorId()).getLast();
        this.core.navigation.states.put(second, ai.epic.core.api.navigation.NavigationState.FAILED);
        this.pass(1_001L);
        this.pass(1_001L + VillagerRequestWalks.STALL_TICKS);
        assertEquals(VillagerRequestState.FAILED, this.status(missed).state());
        assertEquals("failed", this.status(missed).outcomeCode());
    }

    @Test
    void aGoToCoreEndsFirstFailsWithCoresCodeAndLogsIt() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 8, 64, 0)
        ), 0L);
        final List<String> warnings = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getLevel() == java.util.logging.Level.WARNING) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final VillagerRequestId id = this.accept(
                new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)), 6000
            );
            this.pass(1L);
            this.pass(2L);
            final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
            this.core.navigation.fail(walk);
            this.pass(3L);
            assertEquals(VillagerRequestState.FAILED, this.status(id).state());
            assertEquals("navigation_failed_no_route", this.status(id).outcomeCode());
            assertTrue(warnings.stream().anyMatch(line -> line.contains("Core ended navigation " + walk.value()
                + " navigation_failed_no_route") && line.contains("before Villagers' stall check")), warnings.toString());
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aGoToCarriedBackOutOfReachOfItsGoalStopsThereAsArrived() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 8, 64, 0)
        ), 0L);
        final VillagerRequestId id = this.accept(
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)), 6000
        );
        this.pass(1L);
        final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        this.core.navigation.states.put(walk, ai.epic.core.api.navigation.NavigationState.MOVING);
        this.pass(2L);
        this.passAt(3L, 30.5D);
        this.passAt(2L + VillagerRequestWalks.LEFT_GOAL_TICKS - 1L, 30.5D);
        assertEquals(VillagerRequestState.RUNNING, this.status(id).state());
        this.passAt(2L + VillagerRequestWalks.LEFT_GOAL_TICKS, 30.5D);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("arrived", this.status(id).outcomeCode());
        assertEquals(List.of(walk), this.core.navigation.cancelled);
    }

    @Test
    void aGiftIsOneExchangeWithTheResidentWalkingToThePlayer() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Give(List.of(new ExchangeLine(BREAD, 2))), 200);

        this.pass(1L);
        final ExchangeRequest exchange = this.trades.requests.getFirst();
        assertEquals(ExchangePartyKind.ACTOR, exchange.first().kind());
        assertEquals(this.baker.actorId().toString(), exchange.first().stableId());
        assertEquals(ExchangePartyKind.PLAYER, exchange.second().kind());
        assertEquals(this.player.toString(), exchange.second().stableId());
        assertEquals(List.of(new ExchangeLine(BREAD, 2)), exchange.firstToSecond());
        assertTrue(exchange.secondToFirst().isEmpty());
        assertTrue(exchange.firstApproaches());
        assertEquals(Optional.of(exchange.requestId()), this.status(id).exchangeId());
        assertEquals("exchanging", this.status(id).outcomeCode());

        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(),
            exchange.requestId().value().toString(), "exchange_completed");
        this.pass(2L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("exchange_completed", this.status(id).outcomeCode());

        final VillagerRequestId refused = this.accept(new VillagerRequestAction.Give(List.of(new ExchangeLine(BREAD, 2))), 200);
        this.pass(3L);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(),
            this.trades.requests.getLast().requestId().value().toString(), "exchange_failed_no_room");
        this.pass(4L);
        assertEquals("exchange_failed_no_room", this.status(refused).outcomeCode());
    }

    @Test
    void aNewVillageNeedProtectsTheNextWithdrawalAfterTheFirstChestMoved() {
        var world = this.world.worldId();
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world, 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world, 14, 64, 0)), 0L);
        final var item = new ItemKey("minecraft:stone");
        final int[] spare = {2};
        VillagerStorehouse.ContentsReader raw = (ignored, x, y, z) -> Map.of(item, 1);
        var stock = new VillagerStoreStock(this.catalog,raw,
            new VillagerChestReads(this.catalog,raw,id->this.world.world(),Logger.getLogger("test")),
            (key,capture)->new VillagerReliefRule.Village(1,0,true,Map.of(item,2),0,0,0,false),
            (resident,capture)->Map.of(item,spare[0]));
        var errands = new VillagerStoreErrands(this.core.inventory,this.core.workOutcomes(),stock,Logger.getLogger("test"));
        errands.obligations(this.ledger);
        this.runner.storeErrands(errands);
        var sale = new VillagerRequestAction.SellFromStore(List.of(new ExchangeLine(item,2)),List.of(new ExchangeLine(EMERALD,1)));
        var id = this.accept(sale,200);
        this.pass(1);
        assertEquals(1,this.core.inventory.transfers.size());
        this.core.inventory.completeTransfer();
        spare[0]=0;
        this.pass(2);
        assertEquals(1,this.core.inventory.transfers.size(),"the second chest's remaining stock is now reserved for a village need");
        assertEquals("store_short",this.status(id).outcomeCode());
        assertEquals(Map.of(item,1),this.owedToStore(),"the first confirmed withdrawal remains owed to its original chest");
        assertTrue(this.trades.requests.isEmpty());
    }

    @Test
    void aStoreSaleFetchesTheGoodsThenExchangesThem() {
        final VillagerRequestId id = this.accept(this.storeSale(), 200);

        this.pass(1L);
        assertEquals("fetching_from_store", this.status(id).outcomeCode());
        final var withdrawal = this.core.inventory.transfers.getLast();
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.WITHDRAW, withdrawal.direction());
        assertEquals(BREAD, withdrawal.item());
        assertEquals(2, withdrawal.amount());
        assertTrue(this.trades.requests.isEmpty(), "no exchange before the goods are carried");

        this.core.inventory.completeTransfer();
        this.pass(2L);
        final ExchangeRequest exchange = this.trades.requests.getFirst();
        assertEquals(List.of(new ExchangeLine(BREAD, 2)), exchange.firstToSecond());
        assertEquals(List.of(new ExchangeLine(EMERALD, 1)), exchange.secondToFirst());
        assertEquals("exchanging", this.status(id).outcomeCode());

        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), exchange.requestId().value().toString(), "exchange_completed");
        this.pass(3L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals(1, this.core.inventory.transfers.size(), "nothing is put back after a sale");
    }

    @Test
    void aStoreBuyerCanWaitWhileTheSellerFetchesBeyondTheOrdinaryLeashAndReturnsItsGoods() {
        final var id=this.accept(this.storeSale(),200);
        this.pass(1);
        this.passAt(2,70);
        assertEquals(VillagerRequestState.RUNNING,this.status(id).state(),"the seller's own fetch did not move the buyer");
        assertTrue(this.trades.requests.isEmpty(),"no charge before goods were fetched");
        this.core.inventory.completeTransfer();
        this.passAt(3,70);
        assertEquals("exchanging",this.status(id).outcomeCode());
        final var exchange=this.trades.requests.getFirst();
        assertTrue(exchange.firstApproaches(),"Core must physically return the seller to its waiting buyer");
        assertEquals(List.of(new ExchangeLine(BREAD,2)),exchange.firstToSecond());
        assertEquals(List.of(new ExchangeLine(EMERALD,1)),exchange.secondToFirst(),"the accepted price is unchanged");
        this.completeLastExchange();
        this.passAt(4,70);
        assertEquals(VillagerRequestState.COMPLETED,this.status(id).state());
        assertTrue(this.ledger.rows().isEmpty(),"actual exchange closes the store's debt exactly as before");
        assertEquals(1,this.trades.requests.size());
        assertEquals(1,this.core.inventory.transfers.size());
    }

    @Test
    void ordinaryFollowStillEndsBeyondFortyEightWhenOnlyItsResidentMovesAway() {
        final var id=this.accept(new VillagerRequestAction.Follow(),200);
        this.pass(1);
        this.passAt(2,70);
        assertEquals(VillagerRequestState.FAILED,this.status(id).state());
        assertEquals("player_lost",this.status(id).outcomeCode());
    }

    @Test
    void aStoreBuyerWhoActuallyLeavesStillFailsAndFetchedGoodsStayOwedToTheStore() {
        final var id=this.accept(this.storeSale(),200);
        this.pass(1);
        this.core.inventory.completeTransfer();
        this.passAt(2,70);
        assertEquals("exchanging",this.status(id).outcomeCode());
        this.online.get(this.player).setX(-40);
        this.passAt(3,70);
        assertEquals("player_lost",this.status(id).outcomeCode());
        assertEquals(VillagerRequestState.FAILED,this.status(id).state());
        assertEquals(Map.of(BREAD,2),this.owedToStore(),"unsold physical goods are not forgiven or sold by words");
        assertTrue(this.owed().isEmpty(),"no payment or refund is invented");
        assertEquals(1,this.trades.requests.size());
        assertEquals(1,this.core.inventory.transfers.size());
        this.online.get(this.player).setX(14);
        final var next=this.accept(this.storeSale(),200);
        this.passAt(4,70);
        assertEquals("player_lost",this.status(next).outcomeCode(),"another request inherits no old waiting anchor");
        assertEquals(1,this.core.inventory.transfers.size());
    }

    @Test
    void aStoreBuyerMayStillAccompanyItsSellerBeyondTheOriginalMeeting() {
        final var id=this.accept(this.storeSale(),200);
        this.pass(1);
        this.online.get(this.player).setX(50);
        this.passAt(2,50);
        this.online.get(this.player).setX(90);
        this.passAt(3,90);
        this.passAt(4,150);
        assertEquals(VillagerRequestState.RUNNING,this.status(id).state(),"the waiting point follows actual meetings, not a fixed new village leash");
        assertTrue(this.trades.requests.isEmpty());
    }



    @Test
    void aStoreSaleWithoutAStoreFailsAtOnce() {
        final VillagerRequestRunner bare = new VillagerRequestRunner(
            this.registry, this.core.navigation, this.core.outcomes(), this.trades, this.core.workOutcomes(), this.core.control,
            this.core.perception, new VillagerRequestPlaces(this.catalog, (kind, observed, x, y, z) -> new Location(observed, x, y, z)),
            id -> Optional.ofNullable(this.online.get(id)), this.living::contains, Logger.getLogger("test"));
        final VillagerRequestId id = this.accept(new VillagerRequestAction.SellFromStore(
            List.of(new ExchangeLine(BREAD, 2)), List.of(new ExchangeLine(EMERALD, 1))), 200);
        bare.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of(), Set.of());
        assertEquals("store_unavailable", this.status(id).outcomeCode());
    }

    @Test
    void aCraftToOrderTakesTheMaterialsCraftsAndDeliversForThePayment() {
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);

        this.pass(1L);
        final ExchangeRequest materials = this.trades.requests.getLast();
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 1)), materials.secondToFirst());
        assertTrue(materials.firstToSecond().isEmpty());
        assertEquals("taking_materials", this.status(id).outcomeCode());
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), materials.requestId().value().toString(), "exchange_completed");

        this.pass(2L);
        assertEquals("crafting", this.status(id).outcomeCode());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:oak_planks", 4));
        this.pass(3L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        this.pass(4L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        this.pass(5L);
        final ExchangeRequest delivery = this.trades.requests.getLast();
        assertEquals(List.of(new ExchangeLine(STICK, 8)), delivery.firstToSecond());
        assertEquals(List.of(new ExchangeLine(EMERALD, 1)), delivery.secondToFirst());
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), delivery.requestId().value().toString(), "exchange_completed");
        this.pass(6L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
    }














    @Test
    void aRequestThatFeedsAStarvingResidentGoesOnAndAtTheEdgeOnlyWithItsPlayerAtHand() {
        // Minds, as director, 2026-11-15: a player may feed or sell food to a starving resident; at the edge it walks nowhere.
        this.runner.starving(actorId -> true);
        final VillagerRequestId fed = this.taking(1L);
        this.pass(1L);
        this.pass(2L);
        assertEquals(VillagerRequestState.RUNNING, this.status(fed).state(), "it takes the bread though it starves: "
            + this.status(fed).outcomeCode());
        this.runner.stop(fed, VillagerRequestState.CANCELLED, "cancelled", 3L);
        this.trades.requests.clear();

        final VillagerRequestId follow = this.accept(new VillagerRequestAction.Follow(), 600);
        this.pass(4L);
        assertEquals(VillagerHireRule.HUNGRY, this.status(follow).outcomeCode(), "a favour still ends at starving");

        this.runner.atTheEdge(actorId -> true);
        this.online.put(this.player, this.world.location(30.0D, 64.0D, 0.5D));
        final VillagerRequestId far = this.taking(5L);
        this.pass(5L);
        assertEquals(VillagerHireRule.HUNGRY, this.status(far).outcomeCode(), "at the edge with its player far: it walks nowhere");
        this.online.put(this.player, this.world.location(12.0D, 64.0D, 0.5D));
        final VillagerRequestId near = this.taking(6L);
        this.pass(6L);
        assertEquals(VillagerRequestState.RUNNING, this.status(near).state(), "at the edge with its player at hand: it takes the bread");
    }

    @Test
    void whetherATradeIsCountedIsDecidedOnceWhenItIsAccepted() {
        // villagers-review on f13c167: the premium's terms and Core's not-counted mark follow one decision, at acceptance.
        final List<ExchangeLine> bread = List.of(new ExchangeLine(BREAD, 2));
        final List<ExchangeLine> emerald = List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1));
        final boolean[] hungryNow = {false};
        this.runner.hungry(actorId -> hungryNow[0]);
        final VillagerRequestId judgedHungry = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, new VillagerRequestAction.Trade(emerald, bread), 600), 0L).requestId();
        this.runner.notCounted(judgedHungry);
        this.pass(1L);
        assertEquals(ai.epic.core.api.trade.ExchangeEconomy.NOT_COUNTED, this.trades.economies.get(this.trades.requests.getLast().requestId()),
            "judged hungry: not counted, though it ate before the exchange");
        this.runner.stop(judgedHungry, VillagerRequestState.CANCELLED, "cancelled", 2L);
        this.trades.requests.clear();

        hungryNow[0] = true;
        this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.Trade(emerald, bread), 600), 100L);
        this.pass(101L);
        assertEquals(ai.epic.core.api.trade.ExchangeEconomy.COUNTED, this.trades.economies.get(this.trades.requests.getLast().requestId()),
            "judged fed, its terms carry no premium: counted, though it is hungry by the exchange");
    }

    /** A TAKE of two bread from the player, with its consent. */
    private VillagerRequestId taking(final long tick) {
        final List<ExchangeLine> bread = List.of(new ExchangeLine(BREAD, 2));
        return this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.Take(bread), 600), tick).requestId();
    }

    @Test
    void aCraftOrderAPlantingAndAPlacingEachEndAtTheHungerEdge() {
        // villagers-review, second look, 2026-11-15 (D, E): every request ends at the edge.
        final boolean[] edge = {false};
        this.runner.starving(actorId -> edge[0]);
        final VillagerPlaceErrands placings = new VillagerPlaceErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(),
            Instant::now);
        placings.obligations(this.ledger);
        this.runner.placeErrands(placings);
        long tick = 1L;
        for (VillagerRequestAction action : List.of(this.stickOrder(), this.planting(List.of(new ExchangeLine(OAK_SAPLING, 1))),
            new VillagerRequestAction.Place(new ExchangeLine(PLANKS, 3)), new VillagerRequestAction.Follow())) {
            edge[0] = false;
            final VillagerRequestId id = this.accept(action, 600);
            if (action instanceof VillagerRequestAction.Place) {
                placings.place(id, List.of(new int[] {12, 64, 1}));
            }
            this.pass(tick++);
            edge[0] = true;
            this.pass(tick++);
            this.pass(tick++);
            assertEquals(VillagerHireRule.HUNGRY, this.status(id).outcomeCode(), action.kind().name());
            this.trades.requests.clear();
        }
    }





    @Test
    void aPlayersOwnSaplingIsTakenAndPlantedOnTheSoilItShowed() {
        final VillagerRequestId id = this.accept(this.planting(List.of(new ExchangeLine(OAK_SAPLING, 1))), 600);

        this.pass(1L);
        assertEquals("taking_seed", this.status(id).outcomeCode());
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_sapling", 1);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(),
            this.trades.requests.getLast().requestId().value().toString(), "exchange_completed");
        this.pass(2L);
        assertEquals("planting", this.status(id).outcomeCode());
        final var planting = this.core.worldActions.last();
        assertEquals(ai.epic.core.api.world.WorldActionKind.USE_ITEM_ON_BLOCK, planting.kind());
        assertEquals("minecraft:grass_block", planting.expectedBlockKey());
        assertEquals(Optional.of(OAK_SAPLING), planting.carriedItem());
        this.core.worldActions.complete();
        this.pass(3L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("planted", this.status(id).outcomeCode());
    }



    @Test
    void aPlantingReadsItsPlaceAgainJustBeforeAndEndsIfAFlowerWasPlantedThere() {
        // Minds, as director, 2026-11-15: the place is read again before the planting, as before each placed block.
        final VillagerRequestId id = this.accept(this.planting(List.of(new ExchangeLine(OAK_SAPLING, 1))), 600);
        final Map<String, String> cells = new HashMap<>();
        this.nextPlant.blocks(new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
                return Optional.of(63);
            }

            @Override
            public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
                return Optional.of(cells.getOrDefault(x + "," + y + "," + z, y <= 63 ? "minecraft:grass_block" : "minecraft:air"));
            }
        });
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_sapling", 1);
        cells.put("12,64,1", "minecraft:poppy");
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(),
            this.trades.requests.getLast().requestId().value().toString(), "exchange_completed");
        this.pass(2L);
        assertEquals("plant_place_changed", this.status(id).outcomeCode(), "a poppy now stands above the soil");
        assertEquals(Map.of(OAK_SAPLING, 1), this.owed(), "the player's sapling is owed back");
    }

    @Test
    void aPlantingWhoseGrassTurnedToDirtStillPlants() {
        // villagers-review on 5995838: dirt is still a sapling's soil.
        final VillagerRequestId id = this.accept(this.planting(List.of(new ExchangeLine(OAK_SAPLING, 1))), 600);
        this.nextPlant.blocks(new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
                return Optional.of(63);
            }

            @Override
            public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
                return Optional.of(y <= 63 ? "minecraft:dirt" : "minecraft:air");
            }
        });
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_sapling", 1);
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(),
            this.trades.requests.getLast().requestId().value().toString(), "exchange_completed");
        this.pass(2L);
        assertEquals("planting", this.status(id).outcomeCode());
        assertEquals("minecraft:dirt", this.core.worldActions.last().expectedBlockKey(), "the soil read is what Core expects");
    }

    /** A planting on grass at 12,63,1, the village's chest at 12,64,0 holding saplings. */
    private VillagerRequestAction.Plant planting(final List<ExchangeLine> playerGives) {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.of(OAK_SAPLING, 20);
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, capture) -> new VillagerReliefRule.Village(1, 0, true, Map.of(OAK_SAPLING, 20), 0, 0, 0, false), (seller, capture) -> Map.of(OAK_SAPLING, 20));
        final VillagerStoreErrands store = new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test"));
        store.obligations(this.ledger);
        this.runner.storeErrands(store);
        final VillagerPlantErrands plants = new VillagerPlantErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(), store,
            Instant::now);
        plants.obligations(this.ledger, Logger.getLogger("test"));
        this.runner.plantErrands(plants);
        this.nextPlant = plants;
        return new VillagerRequestAction.Plant(OAK_SAPLING, playerGives);
    }

    /** An order of eight sticks for a log and an emerald, the crafter carrying nothing and the village's chest empty. */
    private VillagerRequestAction.CraftToOrder stickOrder() {
        this.storeSale();
        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.of();
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, capture) -> new VillagerReliefRule.Village(1, 0, true, Map.of(), 0, 0, 0, false), (seller, capture) -> Map.of());
        final VillagerStoreErrands store = new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test"));
        store.obligations(this.ledger);
        final VillagerCraftOrders orders = new VillagerCraftOrders(stock,
            actorId -> this.core.inventory.snapshot(actorId).value().map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts)
                .orElse(Map.of()),
            view -> Optional.empty(), (crafter, capture, tick) -> Optional.empty(), VillagerTradeAppraiserTest.appraiser());
        final VillagerCraftErrands crafts = new VillagerCraftErrands(this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.workOutcomes(), store, orders,
            view -> Optional.empty(), Logger.getLogger("test"));
        crafts.obligations(this.ledger);
        this.runner.craftErrands(crafts);
        return new VillagerRequestAction.CraftToOrder(new ExchangeLine(STICK, 8),
            List.of(new ExchangeLine(OAK_LOG, 1), new ExchangeLine(EMERALD, 1)));
    }

    /** A sale of two bread for an emerald, with the village's chest at 12,64,0 holding bread. */
    private VillagerRequestAction.SellFromStore storeSale() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.of(BREAD, 32);
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, capture) -> new VillagerReliefRule.Village(1, 0, true, Map.of(BREAD, 32), 0, 0, 0, false), (seller, capture) -> Map.of(BREAD,32));
        this.saleErrands = new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test"));
        this.saleErrands.obligations(this.ledger);
        this.runner.storeErrands(this.saleErrands);
        return new VillagerRequestAction.SellFromStore(List.of(new ExchangeLine(BREAD, 2)), List.of(new ExchangeLine(EMERALD, 1)));
    }

    // --- the ledger: what a request leaves owed is written as the goods come and are used (villagers-review, five looks) ---

    @Test
    void aStoreSaleThatEndsUnsoldLeavesTheBreadOwedToTheStoreAndWalksNothingBack() {
        final VillagerRequestId id = this.accept(this.storeSale(), 200);
        this.pass(1L);
        this.core.inventory.completeTransfer();
        this.pass(2L);
        assertEquals("exchanging", this.status(id).outcomeCode(), "the bread goes out in the sale's exchange");
        this.online.clear();
        this.pass(3L);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state(), "it ends on its own clock");
        assertEquals(Map.of(BREAD, 2), this.owedToStore(), "the bread is the store's, put back later by the ledger");
        assertEquals(1, this.core.inventory.transfers.size(), "no walk back to the chests within the request");
    }

    @Test
    void aConfirmedStoreWithdrawalCannotAdvanceWhileItsLedgerWriteFailed() {
        final var sale = this.storeSale();
        final boolean[] failing = {true};
        var temporary = new VillagerObligations(new VillagerObligationStore(null) {
            @Override void change(List<Step> steps) throws java.io.IOException {
                if (failing[0]) { throw new java.io.IOException("Unavailable original store ledger"); }
                super.change(steps);
            }
        }, () -> this.millis, Logger.getLogger("test"));
        this.saleErrands.obligations(temporary);
        final VillagerRequestId id = this.accept(sale, 200);
        this.pass(1L);
        this.core.inventory.completeTransfer();
        this.pass(2L);
        assertTrue(this.trades.requests.isEmpty(), "physical stock cannot enter a sale before the confirmed debt was recorded");
        assertEquals("waiting_for_store_accounting", this.status(id).outcomeCode());
        assertTrue(temporary.rows().isEmpty());
        failing[0] = false;
        this.pass(3L);
        assertEquals(1, this.trades.requests.size());
        assertEquals(1, this.core.inventory.transfers.size(), "retries the receipt write only");
        assertEquals(Map.of(BREAD, 2), temporary.owedTo(this.baker.resident().identityId(), Optional.empty()));
    }

    @Test
    void depositCompletionIsPolledWithoutRequalifyingOrStartingTheResidentAgain() throws java.io.IOException {
        this.storeSale();
        var chest = new ai.epic.core.api.WorldPosition(this.world.worldId(), "minecraft:overworld", 12, 64, 0, 0, 0);
        UUID character = this.baker.resident().identityId();
        this.ledger.fetched(VillagerRequestId.random(), character, chest, BREAD, 2);
        var due = this.ledger.deposits(Map.of(character, Map.of(BREAD, 2))).getFirst();
        this.saleErrands.deposit(due, this.baker.actorId(), 1L);
        assertTrue(this.saleErrands.depositing(character));
        this.core.inventory.completeTransfer();
        this.saleErrands.pollDepositsAndAccounts(2L);
        this.saleErrands.pollDepositsAndAccounts(3L);
        assertFalse(this.saleErrands.depositing(character));
        assertTrue(this.owedToStore().isEmpty(), "the original chest return retires the original stock debt");
        assertEquals(1, this.core.inventory.transfers.size());
    }

    @Test
    void aStoreCompletionEventWithoutAnAmountCannotCreditOrSellTheEntireRequestedQuantity() {
        final VillagerRequestId id = this.accept(this.storeSale(), 200);
        this.pass(1L);
        this.core.inventory.transferStatusUnavailable = true;
        this.core.inventory.completeTransfer(1);
        this.pass(2L);
        assertTrue(this.trades.requests.isEmpty(), "The completed event has no moved quantity.");
        assertTrue(this.owedToStore().isEmpty());
        this.core.inventory.transferStatusUnavailable = false;
        this.pass(3L);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state());
        assertEquals("store_short", this.status(id).outcomeCode());
        assertEquals(Map.of(BREAD, 1), this.owedToStore());
        assertTrue(this.trades.requests.isEmpty());
        assertEquals(1, this.core.inventory.transfers.size());
    }

    @Test
    void aSaleThatCompletesClosesTheStoresRows() {
        final VillagerRequestId id = this.accept(this.storeSale(), 200);
        this.pass(1L);
        this.core.inventory.completeTransfer();
        this.pass(2L);
        this.completeLastExchange();
        this.pass(3L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertTrue(this.ledger.rows().isEmpty(), "sold: nothing is owed");
    }

    @Test
    void aCraftOrderOwesThePlayerOnlyWhatItsCraftsDidNotTakeAndTheirFloorShare() {
        // villagers-review, fourth look, 2026-11-15: never a product the player did not pay for.
        final VillagerRequestId early = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        assertEquals(Map.of(OAK_LOG, 1), this.owed(), "the log, owed once it moved");
        this.runner.stop(early, VillagerRequestState.CANCELLED, "cancelled", 3L);
        assertEquals(Map.of(OAK_LOG, 1), this.owed(), "a cancel before crafting leaves the log owed");
        this.ledger.rows().forEach(row -> { });

        final VillagerRequestId id = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, this.stickOrder(), 300), 10L).requestId();
        this.pass(11L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(12L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:oak_planks", 4));
        this.pass(13L);
        this.core.inventory.failCraft("no_room");
        this.pass(14L);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state());
        assertEquals(Map.of(OAK_LOG, 1, PLANKS, 4), this.owed(),
            "the first order's log, and the second's log made into four planks: its floor share, the log discharged");
    }

    @Test
    void aCraftsUseComesFromCoresReceiptWithNoPocketReadAndIsWrittenAtAnEndIfCoreCompletedItBeforeTheCancel() {
        // villagers-review on fbe5197 (4); Core API 3.8: the receipt names what every craft took and made.
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:oak_planks", 4));
        // A log comes into the pockets beside the craft: the pockets alone would say no log was taken.
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.pass(3L);
        assertEquals(Map.of(PLANKS, 4), this.owed(), "the receipt discharges the log it took and owes its planks, whatever else came in");

        this.core.inventory.completeCraftUnseen(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 5L);
        assertEquals(Map.of(PLANKS, 2), this.owed(),
            "a craft Core completed before the cancel took has its use written: the two planks left owed, not four");
    }

    @Test
    void everyActualCraftOutputRemainsOwedWhenTheOrderIsCancelled() {
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        // A generic receipt's secondary output stands for a native container remainder;
        // no new vanilla recipe or physical goods are invented by production code.
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:oak_planks", 4, "minecraft:bucket", 3));
        this.pass(3L);
        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 4L);
        assertEquals(Map.of(PLANKS, 4, new ItemKey("minecraft:bucket"), 3), this.owed());
        this.pass(5L);
        assertEquals(Map.of(PLANKS, 4, new ItemKey("minecraft:bucket"), 3), this.owed(), "terminal replay adds no second output credit");
    }

    @Test
    void repeatedOutputStacksAreAggregatedBeforeRoundingThePlayersShare() {
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 3);
        this.completeLastExchange();
        this.pass(2L);
        // Only one of three consumed logs belongs to this player. The generic receipt's
        // two stacks of the same secondary item must round as one item total, not twice.
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -3, "minecraft:oak_planks", 4, "minecraft:bucket", 66));
        this.pass(3L);
        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 4L);
        assertEquals(Map.of(PLANKS, 1, new ItemKey("minecraft:bucket"), 22), this.owed());
    }

    @Test
    void anExactReceiptNeverFabricatesTheRecipesMissingPrimaryOutput() {
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:bucket", 3));
        this.pass(3L);
        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 4L);
        assertEquals(Map.of(new ItemKey("minecraft:bucket"), 3), this.owed(), "only exact actual outputs, never planned four planks");
    }

    @Test
    void aDeliveredCraftOrderOwesNothingAndADeliveryThatNeverMovedGivesNoProduct() {
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -1, "minecraft:oak_planks", 4));
        this.pass(3L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        this.pass(4L);
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        this.pass(5L);
        assertEquals("exchanging", this.status(id).outcomeCode());
        assertTrue(this.owed().isEmpty(), "everything the player gave is in the sticks, which are never owed");
        final ExchangeRequest delivery = this.trades.requests.getLast();
        // The server stops while Core still commits the delivery: the rows stay pending for Core's answer at the next start.
        this.trades.cancelRefusal = "exchange_committing";
        this.runner.stopAll(6L, true);
        this.ledger.settle(exchange -> VillagerObligations.Settled.NOT_MOVED, identity -> Optional.of(Map.of()));
        assertTrue(this.owed().isEmpty(), "a delivery that never moved gives the player nothing they did not pay for");
        assertTrue(this.ledger.rows().stream().noneMatch(row -> row.exchange().equals(Optional.of(delivery.requestId()))));
    }

    @Test
    void anOrdinaryGiveReturnsASupersededPortersLoadWithoutLeavingASecondDebt() {
        final VillagerRequestAction.Hire porter = new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
            List.of(new ExchangeLine(OAK_LOG, 10)), List.of(new ExchangeLine(EMERALD, 2)));
        final VillagerRequestId hire = this.accept(porter, 2_400);
        this.pass(1L);
        this.completeLastExchange();
        this.pass(2L);
        this.runner.stop(hire, VillagerRequestState.CANCELLED, "superseded", 3L);
        assertEquals(Map.of(OAK_LOG, 10), this.owed());
        final VillagerRequestId give = this.accept(new VillagerRequestAction.Give(List.of(new ExchangeLine(OAK_LOG, 4))), 200);
        this.pass(4L);
        assertEquals(Map.of(OAK_LOG, 6), this.owed(), "only the four actually being sent are pending, not still offerable");
        assertEquals(4, this.ledger.rows().stream().filter(row -> row.state() == VillagerObligationStore.State.PENDING_OUT)
            .mapToInt(VillagerObligationStore.Row::amount).sum());
        final ExchangeRequest returned = this.completeLastExchange();
        this.pass(5L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(give).state());
        assertEquals(Map.of(OAK_LOG, 6), this.owed(), "the real partial return discharges only four of the old load");
        this.ledger.settled(returned.requestId(), VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        assertEquals(Map.of(OAK_LOG, 6), this.owed(), "a repeated completion cannot discharge four more");
    }

    @Test
    void aServedPortersLoadIsOwedAndItsPayIsTheVillagesAndAPlayerWhoLeftForfeitsThePay() {
        final VillagerRequestAction.Hire porter = new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
            List.of(new ExchangeLine(OAK_LOG, 10)), List.of(new ExchangeLine(EMERALD, 2)));
        final VillagerRequestId id = this.accept(porter, 2_400);
        this.pass(1L);
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 10), new ExchangeLine(EMERALD, 2)), this.trades.requests.getLast().secondToFirst());
        this.completeLastExchange();
        this.pass(2L);
        this.pass(2_400L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals(Map.of(OAK_LOG, 10), this.owed(), "the load is the player's; the pay was earned");

        final VillagerRequestId left = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), UUID.randomUUID(), porter, 2_400), 3_000L).requestId();
        this.pass(3_001L);
        assertEquals("player_lost", this.status(left).outcomeCode(), "its player is not online");
    }

    @Test
    void aHireItsVillageEndsOwesTheUnservedShareByTheClockAndAParkTheSame() {
        final VillagerRequestAction.Hire porter = new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
            List.of(), List.of(new ExchangeLine(EMERALD, 4)));
        this.accept(porter, 2_400);
        this.pass(1L);
        this.completeLastExchange();
        this.pass(2L);
        this.millis += 2_398L * 50L / 2L;
        this.runner.tick(1_201L, VillagerResidentViews.capture(1_201L, this.baker), Set.of("village-a"), Set.of());
        assertEquals(Map.of(EMERALD, 2), this.owed(), "half the time unserved: half the pay, rounded down");

        final VillagerRequestId parked = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, porter, 2_400), 2_000L).requestId();
        this.pass(2_001L);
        this.completeLastExchange();
        this.pass(2_002L);
        this.millis += 2_398L * 50L / 4L;
        this.runner.stopAll(2_600L, false);
        assertEquals(VillagerRequestState.FAILED, this.status(parked).state());
        assertEquals(Map.of(EMERALD, 2 + 3), this.owed(), "a park is the village's end: three quarters unserved, 3 of 4");
    }

    @Test
    void aPayThatMovesOnlyAsItsHireEndsIsOwedWholeWhoeverEndedIt() {
        // Minds, as director, 2026-11-15 (F): no time served, the whole pay back; and at expiry too (third look, 1).
        final VillagerRequestAction.Hire porter = new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
            List.of(new ExchangeLine(OAK_LOG, 10)), List.of(new ExchangeLine(EMERALD, 4)));
        final VillagerRequestId id = this.accept(porter, 1_200);
        this.pass(1L);
        final ExchangeRequest pay = this.trades.requests.getLast();
        this.trades.cancelRefusal = "exchange_committing";
        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 2L);
        assertEquals("exchange_committing", this.status(id).outcomeCode());
        this.trades.cancelRefusal = null;
        this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), pay.requestId().value().toString(), "exchange_completed");
        this.pass(1_300L);
        assertEquals(VillagerRequestState.CANCELLED, this.status(id).state());
        assertEquals(Map.of(OAK_LOG, 10, EMERALD, 4), this.owed(), "the load and the whole pay, the player having cancelled");
    }

    @Test
    void aStopLeavesAPayCoreStillCommitsPendingAndTheSettlerJudgesItByCoresAnswer() {
        // villagers-review, third and fourth looks: no pass comes after a stop; the row is persisted before Core is given it.
        final VillagerRequestAction.Hire porter = new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
            List.of(new ExchangeLine(OAK_LOG, 10)), List.of(new ExchangeLine(EMERALD, 4)));
        this.accept(porter, 2_400);
        this.pass(1L);
        final ExchangeRequest pay = this.trades.requests.getLast();
        this.trades.cancelRefusal = "exchange_committing";
        this.runner.stopAll(2L, true);
        assertTrue(this.owed().isEmpty(), "nothing owed on a guess");
        assertEquals(2, this.ledger.rows().stream().filter(row -> row.state() == VillagerObligationStore.State.PENDING_IN).count());
        this.ledger.settle(exchange -> exchange.equals(pay.requestId()) ? VillagerObligations.Settled.MOVED : VillagerObligations.Settled.UNKNOWN,
            identity -> Optional.of(Map.of()));
        assertEquals(Map.of(OAK_LOG, 10, EMERALD, 4), this.owed(), "moved, with no time served: the load and the whole pay");
    }

    @Test
    void aStoreSaplingThatFailsToTakeRootOwesThePriceAndTheStoreItsSapling() {
        final VillagerRequestId id = this.accept(this.planting(List.of(new ExchangeLine(EMERALD, 1))), 600);
        this.pass(1L);
        this.core.inventory.completeTransfer();
        this.pass(2L);
        this.completeLastExchange();
        this.pass(3L);
        this.core.worldActions.fail("block_changed");
        this.pass(4L);
        assertEquals("plant_failed_block_changed", this.status(id).outcomeCode());
        assertEquals(Map.of(EMERALD, 1), this.owed(), "the price, the village having failed");
        assertEquals(Map.of(OAK_SAPLING, 1), this.owedToStore(), "and the sapling, the store's");
    }

    @Test
    void aPlacingOwesBackOnlyTheBlocksItDidNotPlace() {
        final VillagerPlaceErrands placings = new VillagerPlaceErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(),
            Instant::now);
        placings.obligations(this.ledger);
        this.runner.placeErrands(placings);
        final VillagerRequestId id = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, new VillagerRequestAction.Place(new ExchangeLine(PLANKS, 3)), 600),
            0L).requestId();
        placings.place(id, List.of(new int[] {12, 64, 1}, new int[] {13, 64, 1}, new int[] {14, 64, 1}));
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_planks", 3);
        this.completeLastExchange();
        this.pass(2L);
        this.core.worldActions.complete();
        this.pass(3L);
        this.core.worldActions.fail("block_changed");
        this.pass(4L);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state());
        assertEquals(Map.of(PLANKS, 2), this.owed(), "one placed, two owed");
    }

    @Test
    void aPlacingReadsEachCellAgainJustBeforeItsBlockAndEndsIfItChanged() {
        // Minds, as director, 2026-11-15, from villagers-review on 17efb8f: Core's own test lets a block replace water.
        final Map<String, String> cells = new HashMap<>();
        final VillagerPlaceErrands placings = new VillagerPlaceErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(),
            Instant::now);
        placings.obligations(this.ledger);
        placings.blocks(new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
                return Optional.of(63);
            }

            @Override
            public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
                return Optional.of(cells.getOrDefault(x + "," + y + "," + z, y < 64 ? "minecraft:dirt" : "minecraft:air"));
            }
        });
        this.runner.placeErrands(placings);
        final VillagerRequestId id = this.authority.accept(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, new VillagerRequestAction.Place(new ExchangeLine(PLANKS, 2)), 600),
            0L).requestId();
        placings.place(id, List.of(new int[] {12, 64, 1}, new int[] {13, 64, 1}));
        cells.put("12,64,1", "minecraft:short_grass");
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_planks", 2);
        this.completeLastExchange();
        this.pass(2L);
        assertEquals("minecraft:short_grass", this.core.worldActions.last().expectedBlockKey(), "the grass read is what Core expects");
        this.core.worldActions.complete();
        cells.put("13,64,1", "minecraft:water");
        this.pass(3L);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state());
        assertEquals("place_cell_changed", this.status(id).outcomeCode(), "water came into the cell: the rest is not placed");
        assertEquals(Map.of(PLANKS, 1), this.owed(), "the block not placed is owed back");
    }

    @Test
    void aResidentDeadOrGoneEndsItsRequestOnItsOwnClockAndClosesWhatItOwed() {
        // villagers-review on 7c332f1 (1): a request waited forever on a dead actor's pockets.
        final VillagerRequestId id = this.accept(this.stickOrder(), 300);
        this.pass(1L);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 1);
        this.completeLastExchange();
        this.pass(2L);
        this.core.inventory.unreadable.add(this.baker.actorId());
        this.runner.tick(3L, VillagerResidentViews.capture(3L), Set.of(), Set.of());
        assertEquals("resident_not_observed", this.status(id).outcomeCode(), "it ends at once, whatever can be read");
        assertEquals(Map.of(OAK_LOG, 1), this.owed(), "the log stays owed, by identity");
        this.ledger.forget(this.baker.resident().identityId());
        assertTrue(this.ledger.rows().isEmpty(), "dead or replaced: its body dropped what it carried");
    }

    @Test
    void anExchangeCoreKeepsEndingForItsPauseIsAskedAgainOnlyForAWhile() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Give(List.of(new ExchangeLine(BREAD, 2))), 6_000);
        long tick = 1L;
        this.pass(tick);
        for (int asked = 1; this.status(id).state() == VillagerRequestState.RUNNING && asked < 100; asked++) {
            assertEquals(asked, this.trades.requests.size(), "asked again after each end on the pause");
            this.core.events.publish(CoreEventKind.EXCHANGE, this.baker.actorId(), this.trades.requests.getLast().requestId().value().toString(),
                "exchange_failed_approach_refused_planning_paused_for_server_pressure");
            tick += 100L;
            this.pass(tick);
            if (this.status(id).state() == VillagerRequestState.RUNNING) {
                assertEquals("waiting_busy", this.status(id).outcomeCode());
                this.pass(++tick);
            }
        }
        assertEquals(VillagerRequestState.FAILED, this.status(id).state(), "a request always ends");
        assertEquals("resident_busy", this.status(id).outcomeCode());
        assertTrue(tick <= 1L + VillagerRequestRunner.BUSY_LIMIT_TICKS + 300L, "within the busy limit of the first such end");
    }

    @Test
    void aCancelWaitsForAnExchangeCoreIsSettlingAndEndsWithItsResult() {
        final List<ExchangeLine> emeralds = List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1));
        final VillagerRequestId id = this.authority.accept(new VillagerResidentRequest(
            MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.Trade(List.of(new ExchangeLine(BREAD, 3)), emeralds), 200), 0L).requestId();
        this.pass(1L);
        assertEquals(emeralds, this.trades.requests.getFirst().secondToFirst());
        this.trades.cancelRefusal = "exchange_committing";

        final VillagerRequestStatus stopping = this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 2L).orElseThrow();
        assertEquals(VillagerRequestState.RUNNING, stopping.state());
        assertEquals("exchange_committing", stopping.outcomeCode());
        assertTrue(this.runner.committing(id));

        this.trades.completed.add(this.trades.requests.getFirst().requestId());
        this.pass(3L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("exchange_completed", this.status(id).outcomeCode());
    }

    @Test
    void aFightIsCoresDirectedFightAndEndsWhenItDoes() {
        final UUID zombie = UUID.randomUUID();
        this.core.control.reportEngagements = true;
        this.living.add(zombie);
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Fight(zombie), 200);

        this.pass(1L);
        assertEquals(zombie, this.core.control.engagements.get(this.baker.actorId()));
        this.pass(2L);
        assertEquals("fighting", this.status(id).outcomeCode());

        this.core.control.engagements.remove(this.baker.actorId());
        this.living.remove(zombie);
        this.pass(3L);
        assertEquals(VillagerRequestState.COMPLETED, this.status(id).state());
        assertEquals("target_defeated", this.status(id).outcomeCode());
    }

    @Test
    void aDefenderFollowsThePlayerAndGoesForTheHostileMobNearIt() {
        final UUID cow = UUID.randomUUID();
        final UUID zombie = UUID.randomUUID();
        final UUID distant = UUID.randomUUID();
        this.core.perception.scenes.put(this.baker.actorId(), List.of(
            FakePerception.entity(cow, "minecraft:cow", false, 15.0D, 0.5D),
            FakePerception.entity(zombie, "minecraft:zombie", true, 17.0D, 0.5D),
            FakePerception.entity(distant, "minecraft:zombie", true, 40.0D, 0.5D)
        ));
        this.core.control.reportEngagements = true;
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Defend(), 200);

        this.pass(1L);
        assertEquals(this.player, this.core.navigation.submissions.getFirst().follow().orElseThrow().entityId());
        assertEquals(zombie, this.core.control.engagements.get(this.baker.actorId()));
        assertEquals("fighting", this.status(id).outcomeCode());

        this.core.control.engagements.remove(this.baker.actorId());
        this.core.perception.scenes.put(this.baker.actorId(), List.of());
        this.pass(2L);
        assertEquals("defending", this.status(id).outcomeCode());
        assertEquals(1, this.core.navigation.submissions.size());
    }

    @Test
    void nothingStartsWhileCoresReflexHasTheResident() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Follow(), 200);

        this.runner.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of(), Set.of(this.baker.actorId()));

        assertTrue(this.core.navigation.submissions.isEmpty());
        assertEquals("waiting_for_reflex", this.status(id).outcomeCode());
        this.pass(2L);
        assertEquals("following", this.status(id).outcomeCode());
    }

    @Test
    void stayFacesThePlayerAndReleasesTheLookAtTheEnd() {
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Stay(), 200);

        this.pass(1L);
        assertEquals(this.player, this.core.control.looks.get(this.baker.actorId()).entityId().orElseThrow());
        assertEquals("standing", this.status(id).outcomeCode());

        this.runner.stop(id, VillagerRequestState.CANCELLED, "cancelled", 2L);
        assertEquals(List.of(this.baker.actorId()), this.core.control.releasedLooks);
        assertFalse(this.runner.committing(id));
    }

    @Test
    void aBusyBodyIsWaitedForThenTheRequestEndsResidentBusy() {
        this.core.navigation.submit(VillagerNavigationRequests.visit(
            this.baker.actorId(), this.world.location(0.0D, 64.0D, 0.0D), ai.epic.core.api.navigation.NavigationPriority.ROUTINE));
        final VillagerRequestId id = this.accept(new VillagerRequestAction.Follow(), 6_000);

        this.pass(1L);
        assertEquals("waiting_busy", this.status(id).outcomeCode());
        this.pass(1L + VillagerRequestRunner.BUSY_LIMIT_TICKS);
        assertEquals(VillagerRequestState.RUNNING, this.status(id).state());
        this.pass(2L + VillagerRequestRunner.BUSY_LIMIT_TICKS);
        assertEquals(VillagerRequestState.FAILED, this.status(id).state());
        assertEquals("resident_busy", this.status(id).outcomeCode());
    }

    @Test
    void outcomeCodesKeepOnlySafeCharacters() {
        assertEquals("navigation_failed_no_route", VillagerRequestRunner.code("navigation_failed_no_route"));
        assertEquals("exchange_failed_a_b", VillagerRequestRunner.code("Exchange_failed_a-b"));
        assertEquals("core_refused", VillagerRequestRunner.code(""));
    }

    @Test
    void approvedPlayerCostCannotCrossAChangedBodyAtActualExchangeBoundary() {
        var id=this.taking(0);this.authority.currentBody=false;this.pass(1);
        assertEquals("player_approval_required",this.status(id).outcomeCode());
        assertTrue(this.trades.requests.isEmpty());
    }

    @Test
    void lostCoreSubmitReplyAndUnknownCancelKeepOriginalOperationInReviewWithoutRetry() {
        var id=this.taking(0);this.trades.throwAfterAccept=true;this.trades.cancelUnknown=true;
        this.pass(1);assertEquals(1,this.trades.requests.size());
        this.pass(2);assertEquals(1,this.trades.requests.size());
        this.pass(10000);assertEquals(1,this.trades.requests.size());
        var result=this.authority.read(id.value(),MINDS,this.player);
        assertEquals(ai.epic.villagers.api.VillagerPlayerApproval.State.REVIEW_REQUIRED,result.state());
        assertEquals(id,result.requestId().orElseThrow());
        assertEquals(0,this.owed().values().stream().mapToInt(Integer::intValue).sum(),"unknown payment never invents a refund");
    }

    private VillagerRequestId accept(final VillagerRequestAction action, final int maxTicks) {
        final VillagerRequestId id = this.authority.accept(new VillagerResidentRequest(
            MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player, action, maxTicks), 0L).requestId();
        if (action instanceof VillagerRequestAction.Plant && this.nextPlant != null) {
            this.nextPlant.place(id, new VillagerPlantRule.Pointed(12, 63, 1, "minecraft:grass_block", "minecraft:air"));
        }
        return id;
    }

    /** The planting stages the next planting is placed with. */
    private VillagerPlantErrands nextPlant;

    private void pass(final long tick) {
        this.runner.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(), Set.of());
    }

    /** A pass with the baker standing at another x on its row. */
    private void passAt(final long tick, final double x) {
        final Location at = this.baker.position().clone();
        at.setX(x);
        final VillagerResidentView moved = new VillagerResidentView(
            this.baker.resident(), this.baker.snapshot(), this.baker.world(), at, VillagerDailyPhase.ACTIVE, false,
            this.baker.villageKey(), this.baker.villageCenter()
        );
        this.runner.tick(tick, VillagerResidentViews.capture(tick, moved), Set.of(), Set.of());
    }

    private VillagerRequestStatus status(final VillagerRequestId id) {
        return this.registry.status(id).orElseThrow();
    }

    private VillagerResidentView baker(final VillagerDailyPhase phase, final boolean onDuty) {
        return new VillagerResidentView(
            this.baker.resident(), this.baker.snapshot(), this.baker.world(), this.baker.position(), phase, onDuty,
            this.baker.villageKey(), this.baker.villageCenter()
        );
    }

    /** Exchange double: records requests, reports completed ones, and refuses a cancel when told. */
    private static final class FakeTrades implements TradeService {
        private boolean throwAfterAccept,cancelUnknown;
        private final List<ExchangeRequest> requests = new ArrayList<>();
        private final Set<ExchangeRequestId> completed = new HashSet<>();
        private String cancelRefusal;

        @Override
        public ApiResult<ExchangeRequestId> exchange(final ExchangeRequest request) {
            return this.exchange(request, ai.epic.core.api.trade.ExchangeEconomy.COUNTED);
        }

        /** How each exchange was to be counted in Core's economy, by request. */
        final Map<ExchangeRequestId, ai.epic.core.api.trade.ExchangeEconomy> economies = new HashMap<>();

        @Override
        public ApiResult<ExchangeRequestId> exchange(final ExchangeRequest request, final ai.epic.core.api.trade.ExchangeEconomy economy) {
            this.requests.add(request);
            this.economies.put(request.requestId(), economy);
            if(this.throwAfterAccept){throw new IllegalStateException("lost native exchange reply");}
            return ApiResult.accepted(request.requestId());
        }

        @Override
        public ApiResult<ExchangeStatus> cancel(final PluginKey submitter, final ExchangeRequestId requestId) {
            if(this.cancelUnknown){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"cancel_unknown","fixture");}
            if (this.cancelRefusal != null) {
                return ApiResult.failure(ApiOutcome.CONFLICT, this.cancelRefusal, "fixture");
            }
            return ApiResult.success(new ExchangeStatus(requestId, ExchangeState.REJECTED, "cancelled", Instant.now()));
        }

        @Override
        public ApiResult<ExchangeStatus> status(final ExchangeRequestId requestId) {
            return ApiResult.success(new ExchangeStatus(
                requestId, this.completed.contains(requestId) ? ExchangeState.COMPLETED : ExchangeState.APPROACHING,
                "fixture", Instant.now()
            ));
        }

        @Override
        public ApiResult<CompletedTradeRecord> completed(final ExchangeRequestId requestId) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "trade_not_found", "fixture");
        }

        @Override
        public ApiResult<List<CompletedTradeRecord>> history(final ActorId actorId, final int maxResults) {
            throw new UnsupportedOperationException();
        }
    }
}
