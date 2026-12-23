package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.state.ActorPose;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerWait;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerResidentWaits} over the real owners of its rules: a rule that stops everything is said
 * alone, each other one with the value its owner holds and what ends it, and a resident nothing holds has none. Reading
 * twice gives the same answer, since no owner is changed by it.
 */
final class VillagerResidentWaitsTest {
    private static final long NOW = 1_000L;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Logger logger = Logger.getLogger("test");
    private final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(this.logger);
    private final VillagerVillageAlert alert = new VillagerVillageAlert();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerTrappedBodies trapped = new VillagerTrappedBodies(actorId -> Optional.of(ActorPose.CRAWLING), this.logger);
    private final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
    private final VillagerCutOff cutOff = new VillagerCutOff(this.logger);
    private final VillagerWakeStagger wake = new VillagerWakeStagger(this.logger);
    private final Set<ActorId> unarmed = new HashSet<>();
    private final Set<UUID> onTheRoad = new HashSet<>();
    private final Map<UUID, VillagerMissingResident> missing = new HashMap<>();
    private VillagerResidentParking.State parking = VillagerResidentParking.State.ACTIVE;
    private int[] chests = {0, 3};
    private VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 4, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private VillagerOccupation occupation = VillagerOccupation.IDLE;

    private final VillagerResidentWaits waits = new VillagerResidentWaits(new VillagerResidentWaits.Sources() {
        @Override
        public VillagerResidentParking.State parking() {
            return VillagerResidentWaitsTest.this.parking;
        }

        @Override
        public boolean relocating(final UUID identityId) {
            return VillagerResidentWaitsTest.this.onTheRoad.contains(identityId);
        }

        @Override
        public Optional<VillagerMissingResident> missing(final UUID identityId) {
            return Optional.ofNullable(VillagerResidentWaitsTest.this.missing.get(identityId));
        }

        @Override
        public Set<ActorId> shelteringUnarmed() {
            return VillagerResidentWaitsTest.this.unarmed;
        }

        @Override
        public int[] chests(final String villageKey) {
            return VillagerResidentWaitsTest.this.chests;
        }
    }, this.rest, this.alert, this.engagements, this.trapped, this.upkeep, this.cutOff, this.wake, () -> NOW);

    @BeforeEach
    void aPlayerIsOnline() {
        this.rest.update(1L, 1);
        this.core.actors.register(this.mason.snapshot());
        this.core.state.food.put(this.mason.actorId(), 20);
    }

    private ApiResult<VillagerResidentActivity> activity() {
        return ApiResult.success(new VillagerResidentActivity(this.mason.actorId(), this.mason.resident().identityId(),
            ActorLifecycleState.ACTIVE, true, Optional.empty(), this.mason.snapshot().position(), this.mason.phase(), this.mason.onDuty(),
            this.occupation, Optional.empty(), false, Optional.empty(), NOW));
    }

    private List<VillagerWait> read(final List<VillagerWish> wishes) {
        final List<VillagerWait> read = this.waits.of(this.mason.resident(), Optional.of(this.mason), this.activity(), wishes);
        assertEquals(read, this.waits.of(this.mason.resident(), Optional.of(this.mason), this.activity(), wishes), "a look changes nothing");
        return read;
    }

    /** The one wait there is. */
    private VillagerWait only() {
        final List<VillagerWait> read = this.read(List.of());
        assertEquals(1, read.size(), read::toString);
        return read.getFirst();
    }

    private VillagerWait unread(final String code) {
        final List<VillagerWait> read = this.waits.of(this.mason.resident(), Optional.empty(),
            ApiResult.failure(ApiOutcome.UNAVAILABLE, code, "Why."), List.of());
        assertEquals(1, read.size());
        return read.getFirst();
    }

    @Test
    void nothingHoldsAFedResidentInItsWorkingHours() {
        assertTrue(this.read(List.of()).isEmpty());
    }

    @Test
    void whatStopsEverythingIsSaidAlone() {
        this.chests = new int[] {2, 3};
        this.onTheRoad.add(this.mason.resident().identityId());
        assertTrue(this.only().satisfiedBy().contains((int) VillagerRelocations.ARRIVED_BLOCKS + " blocks"));

        this.rest.update(2L, 0);
        this.rest.update(2L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0);
        assertEquals(new VillagerWait("The villages rest while no player is online: no work, walk or visit begins.", "the villages rest",
            "a player joins the server"), this.only());

        this.parking = VillagerResidentParking.State.PARKED;
        assertEquals("parking is parked", this.only().saw());
        assertEquals("an operator runs /epicaivillagers unpark", this.only().satisfiedBy());
        this.parking = VillagerResidentParking.State.RESTORING;
        assertEquals("the restore ends", this.only().satisfiedBy());
    }

    @Test
    void oneMissingSinceAnUnparkSaysWhatFailedAndWhenTheNextTryComes() {
        final UUID identity = this.mason.resident().identityId();
        this.missing.put(identity, new VillagerMissingResident(this.mason.resident(), 3, "safe_spawn_unavailable", Instant.EPOCH, 95L, false,
            Optional.empty(), true, true));
        final VillagerWait waits = this.unread("resident_not_found");
        assertEquals("A resident that an unpark could not bring back keeps its bed, and Core is asked for it again after a growing pause, at most "
            + "10 minutes: where it stood, and from try 10 on at its bed as well.", waits.rule());
        assertEquals("3 tries failed, the last with safe_spawn_unavailable", waits.saw());
        assertEquals("a try succeeds, the next one comes in 95 seconds", waits.satisfiedBy());

        this.missing.put(identity, new VillagerMissingResident(this.mason.resident(), 1, "world_unavailable", Instant.EPOCH, 0L, false,
            Optional.empty(), true, true));
        assertEquals("1 try failed, the last with world_unavailable", this.unread("resident_not_found").saw());
        assertEquals("a try succeeds, the next one is due", this.unread("resident_not_found").satisfiedBy());
        this.missing.put(identity, new VillagerMissingResident(this.mason.resident(), 0, "return_not_on_record", Instant.EPOCH, 0L, true,
            Optional.empty(), true, true));
        assertEquals("it has no body, and no try is on record (return_not_on_record)", this.unread("resident_not_found").saw());
        assertEquals("a try succeeds, a try is under way", this.unread("resident_not_found").satisfiedBy());

        this.rest.update(2L, 0);
        this.rest.update(2L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0);
        assertEquals("the villages rest", this.unread("resident_not_found").saw(), "and at rest nobody is tried again");
    }

    @Test
    void aResidentThatCannotBeReadSaysWhichReadingFailed() {
        assertTrue(this.unread("resident_capture_incomplete").satisfiedBy().contains("next complete reading"));
        assertEquals("resident_not_observed: Why.", this.unread("resident_not_observed").saw());
        assertTrue(this.unread("resident_not_observed").satisfiedBy().contains("its replacement comes"));
        assertTrue(this.unread("resident_not_found").saw().contains("Core listed no actor"));
        assertTrue(this.unread("resident_not_found").satisfiedBy().contains("put back as itself at a dawn"));
        assertEquals("the new resident is recorded", this.unread("resident_replacing").satisfiedBy());
        assertEquals("that reading succeeds", this.unread("something_new").satisfiedBy());

        this.occupation = VillagerOccupation.TRAVELLING;
        final List<VillagerWait> trader = this.waits.of(this.mason.resident(), Optional.empty(), this.activity(), List.of());
        assertEquals(List.of(new VillagerWait("A trader on the road between villages does nothing else.", "it is travelling",
            "it is back in its village")), trader);
    }

    @Test
    void itsDayBeingOverIsGivenWithTheHourItEnds() {
        this.world.time(24_000L + 13_000L);
        this.mason = VillagerResidentViews.withPhase(this.mason, VillagerDailyPhase.SLEEPING, false);

        final VillagerWait asleep = this.only();
        assertEquals("Its day is the standard schedule: home from 10500, asleep from 12500 and up again from 0 ticks of the day.", asleep.rule());
        assertEquals("the time of day is 13000 ticks and it is asleep or in bed", asleep.saw());
        assertEquals("the time of day is 0 ticks, in 11000 ticks", asleep.satisfiedBy());

        this.world.time(11_000L);
        this.mason = VillagerResidentViews.withPhase(this.mason, VillagerDailyPhase.RETURNING_HOME, false);
        assertTrue(this.only().saw().endsWith("it is going home"));
    }

    @Test
    void aNightGuardWithoutItsKitKeepsACiviliansHoursAndOneWithoutAWeaponStaysHome() {
        this.world.time(13_000L);
        this.mason = VillagerResidentViews.view(this.world, 4, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false);
        this.core.state.food.put(this.mason.actorId(), 20);
        assertTrue(this.only().rule().startsWith("A night guard without a sword and armour keeps a civilian's day: home from 10500"),
            this.only().rule());

        this.unarmed.add(this.mason.actorId());
        assertEquals("A guard without a weapon stays at home in bed.", this.only().rule(), "said before its hours");
    }

    @Test
    void anAlarmAndAThunderstormKeepThoseOffDutyIn() {
        this.occupation = VillagerOccupation.SHELTERING;
        assertEquals("Residents off duty shelter from a thunderstorm.", this.only().rule());

        this.alert.update(NOW - 10L, VillagerResidentViews.capture(1L, this.mason), Map.of(), Map.of(), Set.of("village-a"));
        final VillagerWait raid = this.only();
        assertEquals("a raid is under way in its village, and the alarm stands " + (VillagerVillageAlert.ALARM_HOLD_TICKS - 10L)
            + " ticks longer if nothing more is seen", raid.saw());
        this.mason = VillagerResidentViews.withPhase(this.mason, VillagerDailyPhase.ACTIVE, true);
        assertTrue(this.read(List.of()).isEmpty(), "a guard on duty is out for it");
    }

    @Test
    void aHoldNamesItsHolderAndHowLong() {
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"), this.mason.actorId(), "conversation", 200), NOW - 50L);

        final VillagerWait held = this.only();
        assertTrue(held.saw().startsWith("epicai-minds holds it for conversation, 150 ticks longer at most, and it still finishes: "), held.saw());
        this.engagements.settle(Map.of());
        assertEquals("epicai-minds holds it for conversation, 150 ticks longer at most", this.only().saw());
    }

    @Test
    void aTrappedBodyIsGivenWithTheTimeLeft() {
        for (int walk = 0; walk < VillagerTrappedBodies.FAILED_WALKS; walk++) {
            this.trapped.onEvent(new CoreEvent(1L, CoreEventKind.NAVIGATION, Optional.of(this.mason.actorId()), Optional.empty(), "navigation_failed",
                1L, Instant.EPOCH, Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.FAILED,
                    Optional.of(NavigationFailureReason.NO_ROUTE), Optional.of("no_route"), Optional.empty(), Optional.empty())), UUID.randomUUID()));
        }
        this.trapped.tick(NOW - 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(1L, this.mason));
        this.trapped.tick(NOW - VillagerTrappedBodies.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(1L, this.mason));

        assertEquals("it is trapped where it stands, for " + (VillagerTrappedBodies.FIRST_WAIT_TICKS - VillagerTrappedBodies.CHECK_PERIOD_TICKS)
            + " ticks more at most", this.only().saw());
    }

    @Test
    void hungerIsGivenAtItsThreeDepths() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.mason);
        this.core.state.food.put(this.mason.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL);
        this.upkeep.tick(1L, capture, Map.of(), Set.of());
        final VillagerWait starving = this.only();
        assertEquals("its food is 6 of 20 and it carried no food", starving.saw());
        assertTrue(starving.rule().endsWith("does only work that gets food."), starving.rule());

        this.core.state.food.put(this.mason.actorId(), VillagerMealBreaks.EDGE_FOOD_LEVEL);
        this.upkeep.tick(1L + VillagerMealBreaks.CHECK_PERIOD_TICKS, capture, Map.of(), Set.of());
        assertEquals("its food is 4 of 20", this.only().saw());
        assertTrue(this.only().rule().contains("stops all work until its food is above 6"), this.only().rule());

        final VillagerMealBreaks fed = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.core.state.food.put(this.mason.actorId(), 15);
        this.core.inventory.carry(this.mason.actorId(), "minecraft:bread", 3);
        fed.tick(1L, capture, Map.of(), Set.of());
        final VillagerResidentWaits eating = new VillagerResidentWaits(new VillagerResidentWaits.Sources() {
            @Override
            public VillagerResidentParking.State parking() {
                return VillagerResidentParking.State.ACTIVE;
            }

            @Override
            public boolean relocating(final UUID identityId) {
                return false;
            }

            @Override
            public Optional<VillagerMissingResident> missing(final UUID identityId) {
                return Optional.empty();
            }

            @Override
            public Set<ActorId> shelteringUnarmed() {
                return Set.of();
            }

            @Override
            public int[] chests(final String villageKey) {
                return new int[] {0, 0};
            }
        }, this.rest, this.alert, this.engagements, this.trapped, fed, this.cutOff, this.wake, () -> NOW);
        final List<VillagerWait> meal = eating.of(this.mason.resident(), Optional.of(this.mason), this.activity(), List.of());
        assertEquals("A resident below 18 food stops for a meal, at most 400 ticks.", meal.getFirst().rule());
        assertEquals("its food is 15 of 20", meal.getFirst().saw());
    }

    @Test
    void aPlaceItsWalksCannotReachAndItsTurnAfterAWakeAreCountedDown() {
        final Location bed = this.world.location(100.5D, 64.0D, 0.5D);
        final Location here = this.world.location(4.5D, 64.0D, 0.5D);
        for (int walk = 0; walk < 3; walk++) {
            this.cutOff.bedEntryFailed("Resident4", this.mason.actorId(), here, bed, NOW - 10L);
        }
        final long left = this.cutOff.askedAgainIn(this.mason.actorId(), VillagerCutOff.Purpose.HOME, NOW);
        assertEquals("it found no way to its home and is asked again in " + left + " ticks", this.only().saw());

        final VillagerResidentView first = VillagerResidentViews.view(
            this.world, 8, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.wake.wake(NOW, List.of(first, this.mason), view -> view == first);
        final List<VillagerWait> both = this.read(List.of());
        assertEquals(2, both.size());
        assertEquals("its turn, in " + VillagerWakeStagger.GAP_TICKS + " ticks", both.getLast().satisfiedBy());
    }

    @Test
    void whatItNeedsAndLacksAndChestsNotReadComeLast() {
        this.chests = new int[] {2, 3};
        final List<VillagerWait> read = this.read(List.of(
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
                List.of(new ItemKey("minecraft:stone_pickaxe"), new ItemKey("minecraft:wooden_pickaxe")), 1, 0, "a mason needs a pickaxe"),
            new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.FOOD, List.of(new ItemKey("minecraft:bread")), 8, 2, "more food")));

        assertEquals(List.of(
            new VillagerWait("By its role a mason needs a pickaxe.", "it carries 0 of 1 (any pickaxe)", "it gets 1 more: any pickaxe"),
            new VillagerWait("Work that goes by what the village's chests hold waits until all of them can be read.",
                "2 of 3 chests lie in chunks that are not loaded", "somebody stands near those chests")
        ), read, "a want holds nobody");
    }
}
