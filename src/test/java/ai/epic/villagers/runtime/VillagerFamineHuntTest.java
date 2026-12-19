package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFamineHunt} against Core fakes: a village in famine with nine cows in sight sends
 * one resident, not one at the edge, after one adult cow, the nearest, and nobody after a second while that hunt
 * runs; a herd of eight is left alone, the young and the named counting toward it but never struck; a village not
 * in famine or with its alarm up hunts nothing; a hunt past its time is called off; a hunt Core no longer reports
 * is over and the village rests before another; an off-duty guard with sight of prey hunts before a civilian, and another eyewitness can hunt if that guard cannot;
 * and after a hunt the hunter's food goes first to its village's residents at the edge.
 */
final class VillagerFamineHuntTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView mason = this.view(10, "stone_mason");
    private final VillagerResidentView shepherd = this.view(12, "shepherd");
    private Optional<List<VillagerAnimalPenStore.Plan>> pens = Optional.of(List.of());
    private final VillagerFamineHunt hunt = new VillagerFamineHunt(this.core.control, this.core.perception, () -> this.pens, Logger.getLogger("test"));
    private final String key = this.mason.villageKey();

    VillagerFamineHuntTest() {
        this.core.control.reportEngagements = true;
    }

    @Test
    void unreadableCarriedFoodPreventsANewHuntAndEndsOnlyTheOriginalChase() {
        var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new org.bukkit.Location(world, x, y, z));
        var chests = new VillagerChestReads(catalog, VillagerStorehouse.paper(), id -> world.world(), Logger.getLogger("test"));
        var hungry = Set.of(mason.actorId());
        var facts = new VillagerReliefFacts(() -> hungry, core.inventory, chests,
            (key, world) -> new VillagerFarmWorkCoordinator.FieldCounts(0,0,0,0,0,0,0), key -> 0, key -> true);
        var capture = this.capture(1, mason, shepherd);
        var cows = this.herd("minecraft:cow", 9, 20);
        this.sees(cows, mason, shepherd);
        java.util.function.LongConsumer check = tick -> this.hunt.tick(tick, capture,
            village -> facts.famine(village, capture), hungry, Set.of(), Set.of());
        core.inventory.carry(shepherd.actorId(), "minecraft:bread", 1);
        core.inventory.unreadable.add(shepherd.actorId());
        check.accept(1);
        assertTrue(core.control.engagements.isEmpty(), "one unobserved pocket is not proof of a foodless village");
        core.inventory.unreadable.clear();
        check.accept(101);
        assertTrue(core.control.engagements.isEmpty(), "the hidden loaf is revealed");
        core.inventory.carry(shepherd.actorId(), "minecraft:bread", 0);
        check.accept(201);
        assertEquals(cows.getFirst().entityId(), core.control.engagements.get(shepherd.actorId()));
        core.inventory.unreadable.add(mason.actorId());
        check.accept(301);
        assertTrue(core.control.engagements.isEmpty(), "the hunter stops when another resident's food is no longer readable");
        core.inventory.unreadable.clear();
        check.accept(301 + VillagerFamineHunt.AFTER_HUNT_TICKS);
        assertEquals(cows.getFirst().entityId(), core.control.engagements.get(shepherd.actorId()));
    }

    @Test
    void aMissingVillageRosterAtRecheckReleasesTheOriginalPreyAndAdmitsNoHunt() {
        var cows = this.herd("minecraft:cow", 9, 20);
        this.sees(cows, mason, shepherd);
        var hungry = Set.of(mason.actorId());
        this.tick(1, true, hungry, mason, shepherd);
        assertEquals(cows.getFirst().entityId(), core.control.engagements.get(shepherd.actorId()));
        var missing = VillagerResidentCapture.incomplete(101);
        this.hunt.tick(101, missing, key -> { throw new AssertionError("no new famine decision from a missing roster"); },
            hungry, Set.of(), Set.of());
        assertTrue(core.control.engagements.isEmpty());
        assertTrue(this.hunt.activeActorIds().isEmpty());
    }

    @Test
    void aVillageInFamineKillsOneAnimalBeyondTheHerdItKeeps() {
        final List<VisibleEntityFact> cows = this.herd("minecraft:cow", 9, 20.0D);
        this.sees(cows, this.mason, this.shepherd);
        // The mason is at the edge: it does nothing. The shepherd hunts.
        this.tick(1L, true, Set.of(this.mason.actorId()), this.mason, this.shepherd);
        assertEquals(Set.of(this.shepherd.actorId()), this.hunt.activeActorIds());
        assertEquals(cows.getFirst().entityId(), this.core.control.engagements.get(this.shepherd.actorId()), "the nearest adult");
        this.tick(1L + VillagerFamineHunt.CHECK_PERIOD_TICKS, true, Set.of(), this.mason, this.shepherd);
        assertEquals(1, this.core.control.engagements.size(), "one hunter at a time");

        // Core no longer reports the fight: the cow is dead or lost. The village rests, then may hunt again.
        this.core.control.engagements.clear();
        this.tick(300L, true, Set.of(this.mason.actorId()), this.mason, this.shepherd);
        assertTrue(this.hunt.activeActorIds().isEmpty());
        assertEquals(Map.of(this.shepherd.actorId(), Set.of(this.mason.actorId())), this.hunt.feeds(this.capture(300L, this.mason, this.shepherd),
            Set.of(this.mason.actorId())), "the hunter's food goes first to the one at the edge");
        this.tick(400L, true, Set.of(this.mason.actorId()), this.mason, this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty(), "it rests before another");
        this.tick(300L + VillagerFamineHunt.AFTER_HUNT_TICKS, true, Set.of(this.mason.actorId()), this.mason, this.shepherd);
        assertEquals(1, this.core.control.engagements.size());
    }

    @Test
    void aHerdOfEightTheYoungAndTheNamedAreLeftAlone() {
        this.sees(this.herd("minecraft:cow", 8, 20.0D), this.shepherd);
        this.tick(1L, true, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty(), "eight are kept");

        // Ten pigs, of which the two nearest are a piglet and a named one: the third is taken.
        final List<VisibleEntityFact> pigs = new ArrayList<>(this.herd("minecraft:pig", 8, 30.0D));
        final VisibleEntityFact piglet = this.animal("minecraft:pig", 14.0D, Map.of("baby", "true"), Optional.empty());
        final VisibleEntityFact named = this.animal("minecraft:pig", 15.0D, Map.of(), Optional.of("Hamlet"));
        pigs.add(piglet);
        pigs.add(named);
        this.sees(pigs, this.shepherd);
        assertFalse(VillagerFamineHunt.huntable(piglet));
        assertFalse(VillagerFamineHunt.huntable(named));
        this.tick(1L + VillagerFamineHunt.NONE_FOUND_TICKS, true, Set.of(), this.shepherd);
        assertEquals(pigs.getFirst().entityId(), this.core.control.engagements.get(this.shepherd.actorId()));
    }

    @Test
    void noFamineNoHuntAndNoneUnderAnAlarmOrBeyondItsTime() {
        this.sees(this.herd("minecraft:sheep", 12, 20.0D), this.shepherd);
        this.tick(1L, false, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty(), "the village has food");
        this.hunt.tick(1L + VillagerFamineHunt.CHECK_PERIOD_TICKS, this.capture(2L, this.shepherd), village -> true, Set.of(), Set.of(this.key), Set.of());
        assertTrue(this.core.control.engagements.isEmpty(), "its alarm is up");
        this.tick(400L, true, Set.of(), this.shepherd);
        assertEquals(1, this.core.control.engagements.size());
        this.tick(400L + VillagerFamineHunt.HUNT_TICKS, true, Set.of(), this.shepherd);
        assertEquals(List.of(this.shepherd.actorId()), this.core.control.disengaged, "called off by this owner's clock");
        assertTrue(this.hunt.activeActorIds().isEmpty());
    }

    @Test
    void anOffDutyGuardHuntsFirstAndAHoldCallsItOff() {
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 30, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        this.sees(this.herd("minecraft:chicken", 9, 20.0D), guard, this.shepherd);
        this.tick(1L, true, Set.of(), this.shepherd, guard);
        assertEquals(Set.of(guard.actorId()), this.hunt.activeActorIds());
        assertTrue(this.hunt.preempt(guard.actorId(), 2L));
        assertEquals(List.of(guard.actorId()), this.core.control.disengaged);
        assertFalse(this.hunt.preempt(guard.actorId(), 3L));
    }

    @Test
    void aFreeResidentWhoSeesWildSurplusCanHuntWhenThePreferredGuardCannotSeeIt() {
        final var guard = VillagerResidentViews.view(
            this.world, 30, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        final var cows = this.herd("minecraft:cow", 9, 20);
        this.sees(cows, this.mason);
        this.sees(List.of(), guard);

        this.tick(1, true, Set.of(), this.mason, guard);

        assertEquals(Map.of(this.mason.actorId(), cows.getFirst().entityId()), this.core.control.engagements);
    }

    @Test
    void aGuardAlreadyFightingRetainsItsOwnTargetWhileAnotherEyewitnessHunts() {
        final var guard = VillagerResidentViews.view(
            this.world, 30, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        final var cows = this.herd("minecraft:cow", 9, 20);
        this.sees(cows, guard, this.mason);
        final UUID existingTarget = UUID.randomUUID();
        this.core.control.engagements.put(guard.actorId(), existingTarget);

        this.tick(1, true, Set.of(), this.mason, guard);

        assertEquals(Map.of(guard.actorId(), existingTarget, this.mason.actorId(), cows.getFirst().entityId()),
            this.core.control.engagements);
        assertEquals(Set.of(this.mason.actorId()), this.hunt.activeActorIds());
    }

    @Test
    void twoBreedersInANeighboursPenCannotAuthorizeHuntingTheEightWildCows() {
        var herd = new ArrayList<>(this.herd("minecraft:cow", 8, 34));
        herd.add(this.animal("minecraft:cow", 20.5, Map.of(), Optional.empty()));
        herd.add(this.animal("minecraft:cow", 21.5, Map.of(), Optional.empty()));
        this.pens = Optional.of(List.of(this.pen(18)));
        this.sees(herd, this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty());
        herd.add(this.animal("minecraft:cow", 42.5, Map.of(), Optional.empty()));
        this.sees(herd, this.shepherd);
        this.tick(1 + VillagerFamineHunt.NONE_FOUND_TICKS, true, Set.of(), this.shepherd);
        assertEquals(herd.getFirst().entityId(), this.core.control.engagements.get(this.shepherd.actorId()));
    }

    @Test
    void theSameHuntedCowEnteringAPenEndsOnlyItsOriginalChase() {
        var herd = this.herd("minecraft:cow", 9, 20);
        this.sees(herd, this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        var target = this.core.control.engagements.get(this.shepherd.actorId());
        assertEquals(herd.getFirst().entityId(), target);
        this.pens = Optional.of(List.of(this.pen(40)));
        var entered = new ArrayList<>(herd);
        var relocated = this.animal("minecraft:cow", 42.5, Map.of(), Optional.empty());
        entered.set(0, new VisibleEntityFact(target, Optional.empty(), relocated.entityTypeKey(), relocated.position(),
            relocated.displayName(), relocated.traits(), false));
        this.sees(entered, this.shepherd);
        this.tick(101, true, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty());
        assertTrue(this.hunt.activeActorIds().isEmpty());
    }

    @Test
    void unavailablePenRecordsCannotCertifyWildSurplus() {
        this.pens = Optional.empty();
        this.sees(this.herd("minecraft:pig", 9, 20), this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty());
    }

    @Test
    void anotherWildCowLeavingTheHerdPreservesTheLastEightBeforeTheKill() {
        var herd = this.herd("minecraft:cow", 9, 20);
        this.sees(herd, this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        assertFalse(this.hunt.activeActorIds().isEmpty());
        this.sees(herd.subList(0, 8), this.shepherd);
        this.tick(2, true, Set.of(), this.shepherd);
        assertTrue(this.core.control.engagements.isEmpty());
    }

    @Test
    void incompleteRosterReleasesTheActiveHuntBeforeTheNextAdmissionCheck() {
        this.sees(this.herd("minecraft:cow", 9, 20), this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        assertEquals(Set.of(this.shepherd.actorId()), this.hunt.activeActorIds());

        this.hunt.tick(2, VillagerResidentCapture.incomplete(2), key -> true, Set.of(), Set.of(), Set.of());

        assertTrue(this.hunt.activeActorIds().isEmpty());
        assertEquals(List.of(this.shepherd.actorId()), this.core.control.disengaged);
    }

    @Test
    void endingTheHuntLeavesANewReflexTargetAlone() {
        this.sees(this.herd("minecraft:cow", 9, 20), this.shepherd);
        this.tick(1, true, Set.of(), this.shepherd);
        UUID zombie = UUID.randomUUID();
        this.core.control.engagements.put(this.shepherd.actorId(), zombie);
        assertTrue(this.hunt.preempt(this.shepherd.actorId(), 2));
        assertEquals(zombie, this.core.control.engagements.get(this.shepherd.actorId()));
        assertTrue(this.core.control.disengaged.isEmpty());
    }

    @Test
    void twoVillagesSeeingTheSameNineWildCowsCanSpendOnlyOneSurplus() {
        final var neighbour = this.neighbour();
        final var shared = this.herd("minecraft:cow", 9, 20);
        this.sees(shared, this.mason, neighbour);
        this.tick(1, true, Set.of(), this.mason);
        this.tick(101, true, Set.of(), this.mason, neighbour);
        assertEquals(Map.of(this.mason.actorId(), shared.getFirst().entityId()), this.core.control.engagements);
    }

    @Test
    void twoWildSurplusesPermitSeparateTargetsAndTheEarlierHuntSurvivesARecountToNine() {
        final var neighbour = this.neighbour();
        final var shared = this.herd("minecraft:sheep", 10, 20);
        this.sees(shared, this.mason, neighbour);
        this.tick(1, true, Set.of(), this.mason);
        this.tick(101, true, Set.of(), this.mason, neighbour);
        assertEquals(Map.of(this.mason.actorId(), shared.get(0).entityId(), neighbour.actorId(), shared.get(1).entityId()),
            this.core.control.engagements);
        this.sees(shared.subList(0, 9), this.mason, neighbour);
        this.tick(201, true, Set.of(), this.mason, neighbour);
        assertEquals(Map.of(this.mason.actorId(), shared.getFirst().entityId()), this.core.control.engagements);
    }

    @Test
    void aLargerNeighbouringHerdCannotClaimFromTheFirstVillagesBreedingReserve() {
        final var neighbour = this.neighbour();
        final var shared = this.herd("minecraft:pig", 9, 20);
        final var larger = new ArrayList<>(shared);
        larger.addAll(this.herd("minecraft:pig", 2, 45));
        this.sees(shared, this.mason);
        this.sees(larger, neighbour);
        this.tick(1, true, Set.of(), this.mason);
        this.tick(101, true, Set.of(), this.mason, neighbour);
        assertEquals(Map.of(this.mason.actorId(), shared.getFirst().entityId(), neighbour.actorId(), larger.get(9).entityId()),
            this.core.control.engagements);
    }

    @Test
    void disjointNineAnimalHerdsRemainAvailableToTheirOwnVillages() {
        final var neighbour = this.neighbour();
        final var first = this.herd("minecraft:cow", 9, 20);
        final var second = this.herd("minecraft:cow", 9, 38);
        this.sees(first, this.mason);
        this.sees(second, neighbour);
        this.tick(1, true, Set.of(), this.mason);
        this.tick(101, true, Set.of(), this.mason, neighbour);
        assertEquals(Map.of(this.mason.actorId(), first.getFirst().entityId(), neighbour.actorId(), second.getFirst().entityId()),
            this.core.control.engagements);
    }

    private VillagerResidentView neighbour() {
        return new VillagerResidentView(this.shepherd.resident(), this.shepherd.snapshot(), this.world.world(),
            this.shepherd.position(), this.shepherd.phase(), false, "village-b", this.world.location(26, 64, 0));
    }

    private VillagerAnimalPenStore.Plan pen(final int x) {
        return new VillagerAnimalPenStore.Plan(UUID.randomUUID(), "another-village",
            VillagerCoreApiFixture.position(x, 64, 0).worldId(), "minecraft:cow",
            new VillagerAnimalPenLayout.Site(x, 64, -3), "minecraft:oak_fence", "minecraft:oak_fence_gate", true, Optional.empty());
    }

    private void tick(final long tick, final boolean famine, final Set<ActorId> edge, final VillagerResidentView... views) {
        this.hunt.tick(tick, this.capture(tick, views), village -> famine, edge, Set.of(), Set.of());
    }

    private VillagerResidentCapture capture(final long tick, final VillagerResidentView... views) {
        return VillagerResidentViews.capture(tick, views);
    }

    private void sees(final List<VisibleEntityFact> animals, final VillagerResidentView... views) {
        for (VillagerResidentView view : views) {
            this.core.perception.scenes.put(view.actorId(), animals);
        }
    }

    /** A herd of adults, the first nearest the village's residents. */
    private List<VisibleEntityFact> herd(final String type, final int count, final double fromX) {
        final List<VisibleEntityFact> herd = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            herd.add(this.animal(type, fromX + index, Map.of(), Optional.empty()));
        }
        return herd;
    }

    private VisibleEntityFact animal(final String type, final double x, final Map<String, String> traits, final Optional<String> name) {
        return new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), type, VillagerCoreApiFixture.position(x, 64.0D, 0.5D), name, traits, false);
    }

    private VillagerResidentView view(final int bed, final String profession) {
        return VillagerResidentViews.view(this.world, bed, profession, VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }
}
