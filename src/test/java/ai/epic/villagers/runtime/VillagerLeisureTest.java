package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerStanding;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerLeisure} (Villagers API 3.3): with nothing set a resident has no outing; with a friend of
 * its village it walks to the friend and, arrived, the two are told as a visit; a walk out goes to the village feature
 * farthest from it and stands there; a busy resident, or one off its active phase, goes on none; and another owner's
 * claim cancels an outing in Core. Real sight and standing select voluntary social distance and recheck an existing walk.
 */
final class VillagerLeisureTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 20, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observed, x, y, z) -> new Location(observed, x + 0.5D, y, z + 0.5D));
    private final Map<UUID, VillagerRelations> relations = new HashMap<>();
    private final List<String> visits = new ArrayList<>();
    /** The ground's top by column, x then z; 63 everywhere else, under feet at 64. */
    private final Map<String, Integer> tops = new HashMap<>();
    private double roll;
    private final VillagerLeisure leisure = new VillagerLeisure(this.core.navigation, this.core.perception, this.core.outcomes(), this.catalog,
        village -> Optional.empty(), new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
                final Integer roof = VillagerLeisureTest.this.roofs.get(x + "," + z);
                return roof != null ? Optional.of(roof) : Optional.ofNullable(VillagerLeisureTest.this.tops.getOrDefault(x + "," + z, 63));
            }

            @Override
            public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
                if (Integer.valueOf(y).equals(VillagerLeisureTest.this.roofs.get(x + "," + z))) {
                    return Optional.of("minecraft:oak_planks");
                }
                return Optional.of(y <= VillagerLeisureTest.this.tops.getOrDefault(x + "," + z, 63)
                    ? VillagerLeisureTest.this.water.contains(x + "," + z) ? "minecraft:water" : "minecraft:grass_block" : "minecraft:air");
            }
        }, () -> this.roll, Logger.getLogger("test"));
    /** Columns whose ground is water, top to bottom. */
    private final java.util.Set<String> water = new java.util.HashSet<>();
    /** A roof block's height by column, x then z, over the open air above the ground: the sky's highest block there. */
    private final Map<String, Integer> roofs = new HashMap<>();

    VillagerLeisureTest() {
        // Ground under the residents: a walk to one goes to its grounded stance (VillagerBodyStance).
        this.world.floor(63, -40, 80);
        this.leisure.relations(identity -> this.relations.getOrDefault(identity, VillagerRelations.NONE));
        this.leisure.onVisit((visitor, visited) -> this.visits.add(visitor + ">" + visited));
    }

    private void tick(final long tick, final Set<ActorId> busy, final VillagerResidentView... views) {
        this.leisure.tick(tick, VillagerResidentViews.capture(tick, views), Set.of(), busy);
    }

    private VisibleEntityFact person(final UUID nativeId, final ActorId actor, final double x, final double z) {
        return new VisibleEntityFact(nativeId, Optional.ofNullable(actor), actor == null ? "minecraft:player" : "minecraft:mannequin",
            VillagerCoreApiFixture.position(x, 64, z), Optional.empty(), Map.of(), false);
    }

    private void dislikes(final Set<UUID> residents, final Set<UUID> players) {
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(), List.of(),
            new VillagerStanding(Set.of(), residents, Set.of(), players)));
    }

    @Test
    void closeVisibleDislikedPlayerGetsAnOrdinaryWalkAwayWithoutHobbyOrChance() {
        final UUID player = UUID.randomUUID();
        this.roll = 0.99;
        this.dislikes(Set.of(), Set.of(player));
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(player, null, 12.5, 0.5)));
        this.tick(1, Set.of(), this.baker);
        final var original = this.core.navigation.submissions.getFirst();
        assertTrue(original.target().x() < this.baker.position().getX());
        assertEquals(64, original.target().y());
        assertEquals(ai.epic.core.api.navigation.NavigationPriority.ROUTINE, original.priority());
        assertEquals(List.of(this.baker.actorId()), this.core.perception.entitySightReads);
        assertTrue(this.core.perception.sceneReads.isEmpty());
    }

    @Test
    void socialSightUsesOnlyTheObserversCurrentVisibleEntitiesInSuppliedOrder() {
        var first = this.person(UUID.randomUUID(), null, 11, 0);
        var second = this.person(UUID.randomUUID(), null, 12, 0);
        var standing = new VillagerStanding(Set.of(), Set.of(), Set.of(), Set.of(first.entityId(), second.entityId()));
        var capture = VillagerResidentViews.capture(41L, this.baker, this.mason);
        var visible = List.of(second, this.person(UUID.randomUUID(), null, 10, 0), first);
        var sight = this.core.perception;
        sight.sceneTick = 41L;
        sight.scenes.put(this.baker.actorId(), visible);
        assertTrue(VillagerSocialSpace.seen(this.baker, standing, capture, sight, 40L).isEmpty());
        assertEquals(List.of(second, first), VillagerSocialSpace.seen(this.baker, standing, capture, sight, 41L));
        assertEquals(List.of(second, first), VillagerSocialSpace.seen(this.baker, standing, capture, sight, 61L));
        assertTrue(VillagerSocialSpace.seen(this.baker, standing, capture, sight, 62L).isEmpty());
        assertEquals(java.util.Collections.nCopies(4, this.baker.actorId()), sight.entitySightReads);
        assertTrue(sight.sceneReads.isEmpty());

        // An older adapter implements only scene. Use the real Core interface default projection.
        // Its otherwise valid facts are rejected if the original snapshot belongs to another actor.
        var legacyActor = new java.util.concurrent.atomic.AtomicReference<>(this.baker.actorId());
        sight.scenes.put(this.mason.actorId(), visible);
        var legacy = (PerceptionService) java.lang.reflect.Proxy.newProxyInstance(PerceptionService.class.getClassLoader(),
            new Class<?>[]{PerceptionService.class}, (proxy, method, args) -> {
                if (method.isDefault()) {
                    return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                }
                assertEquals("scene", method.getName());
                assertEquals(this.baker.actorId(), args[0]);
                return sight.scene(legacyActor.get());
            });
        assertEquals(List.of(second, first), VillagerSocialSpace.seen(this.baker, standing, capture, legacy, 41L));
        legacyActor.set(this.mason.actorId());
        assertTrue(VillagerSocialSpace.seen(this.baker, standing, capture, legacy, 41L).isEmpty());
        assertEquals(List.of(this.baker.actorId(), this.mason.actorId()), sight.sceneReads);
    }

    @Test
    void aDislikedResidentMustBeTheCurrentCharacterAndVisibleNativeBody() {
        final var character = this.mason.resident().identityId();
        final var body = ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.mason.snapshot()).orElseThrow();
        this.dislikes(Set.of(character), Set.of());
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(character, null, 8.5, 0.5),
            this.person(UUID.randomUUID(), this.mason.actorId(), 8.5, 0.5)));
        this.tick(1, Set.of(), this.baker, this.mason);
        assertTrue(this.core.navigation.submissions.isEmpty());
        this.core.perception.sceneTick = 201;
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(body, this.mason.actorId(), 8.5, 0.5)));
        this.tick(201, Set.of(), this.baker, this.mason);
        assertTrue(this.core.navigation.submissions.getFirst().target().x() > this.baker.position().getX());
    }

    @Test
    void keepAwayAvoidsAnotherDislikedPersonOnTheStraightLineAndUnsafeGround() {
        final UUID east = UUID.randomUUID();
        final UUID west = UUID.randomUUID();
        final var people = List.of(this.person(east, null, 11.5, 0.5), this.person(west, null, 4.5, 0.5));
        this.dislikes(Set.of(), Set.of(east, west));
        this.core.perception.scenes.put(this.baker.actorId(), people);
        for (int x = -8; x < 30; x++) {
            for (int z = 4; z < 19; z++) {
                this.water.add(x + "," + z);
            }
        }
        this.tick(1, Set.of(), this.baker);
        final var goal = this.core.navigation.submissions.getFirst().target();
        assertTrue(goal.z() < this.baker.position().getZ());
        assertTrue(VillagerSocialSpace.clears(this.baker.position(), new Location(this.world.world(), goal.x(), goal.y(), goal.z()), people));
    }

    @Test
    void aRunningWalkRedirectsOnNewSightButAPlayerConversationGetsTheBodyImmediately() {
        final UUID player = UUID.randomUUID();
        this.catalog.observe(this.baker.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 26, 64, 0)), 0);
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(), List.of(VillagerPastime.WALKING_OUT),
            new VillagerStanding(Set.of(), Set.of(), Set.of(), Set.of(player))));
        this.core.perception.scenes.put(this.baker.actorId(), List.of());
        this.tick(1, Set.of(), this.baker);
        final var original = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(player, null, 13.5, 0.5)));
        this.core.perception.sceneTick = 41;
        this.tick(41, Set.of(), this.baker);
        assertEquals(List.of(original), this.core.navigation.cancelled);
        assertEquals(2, this.core.navigation.submissions.size());
        assertTrue(this.core.navigation.submissions.getLast().target().x() < this.baker.position().getX());
        this.tick(42, Set.of(this.baker.actorId()), this.baker);
        assertTrue(this.leisure.activeActorIds().isEmpty());
        assertEquals(2, this.core.navigation.cancelled.size());
        assertEquals(2, this.core.perception.entitySightReads.size());
        assertTrue(this.core.perception.sceneReads.isEmpty());
    }

    @Test
    void staleOrNeutralSightAndBusyOrAlarmedResidentsDoNotStartASocialWalk() {
        final UUID player = UUID.randomUUID();
        this.dislikes(Set.of(), Set.of(player));
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(player, null, 12, 1)));
        this.tick(1, Set.of(this.baker.actorId()), this.baker);
        this.leisure.tick(201, VillagerResidentViews.capture(201, this.baker), Set.of(this.baker.villageKey()), Set.of());
        assertTrue(this.core.perception.sceneReads.isEmpty());
        assertTrue(this.core.perception.entitySightReads.isEmpty());
        this.tick(401, Set.of(), this.baker);
        assertTrue(this.core.navigation.submissions.isEmpty());
        this.core.perception.sceneTick = 601;
        this.core.perception.scenes.put(this.baker.actorId(), List.of(this.person(UUID.randomUUID(), null, 12, 1)));
        this.tick(601, Set.of(), this.baker);
        assertTrue(this.core.navigation.submissions.isEmpty());
    }

    @Test
    void diligenceLeavesOptionalFriendVisitUnstartedThenNeutralRestoresExistingAdmission() {
        this.relations.put(this.baker.resident().identityId(),VillagerRelations.of(List.of(this.mason.resident().identityId()),List.of()));
        final double[] diligence={1.0D};this.leisure.diligence(identity->diligence[0]);
        this.tick(1,Set.of(),this.baker,this.mason);assertTrue(this.core.navigation.submissions.isEmpty());
        diligence[0]=0.5D;this.tick(201,Set.of(),this.baker,this.mason);
        assertEquals(1,this.core.navigation.submissions.size());assertEquals(Set.of(this.baker.actorId()),this.leisure.activeActorIds());
    }

    @Test
    void withNothingSetNobodyGoesOut() {
        this.tick(1L, Set.of(), this.baker, this.mason);
        assertTrue(this.core.navigation.submissions.isEmpty());
    }

    @Test
    void aResidentWalksToItsFriendAndTheTwoAreToldAsAVisit() {
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(this.mason.resident().identityId()), List.of()));
        this.tick(1L, Set.of(), this.baker, this.mason);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(this.mason.position().getX(), this.core.navigation.submissions.getFirst().target().x(), 0.01D);
        assertEquals(Set.of(this.baker.actorId()), this.leisure.activeActorIds());
        final NavigationRequestId walk = this.core.navigation.requestsFor(this.baker.actorId()).getFirst();
        this.core.navigation.arrive(walk);
        this.tick(2L, Set.of(), this.baker, this.mason);
        assertEquals(List.of(this.baker.actorId() + ">" + this.mason.actorId()), this.visits);
        assertTrue(this.leisure.activeActorIds().isEmpty());
        this.tick(2L + VillagerLeisure.CHECK_PERIOD_TICKS, Set.of(), this.baker, this.mason);
        assertEquals(1, this.core.navigation.submissions.size(), "it rests before another outing");
    }

    @Test
    void nobodyIsVisitedWhoDislikesTheVisitor() {
        // villagers-review, 2026-11-15 (11): leisure filtered only the visitor's own dislikes.
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(this.mason.resident().identityId()), List.of()));
        this.relations.put(this.mason.resident().identityId(), VillagerRelations.of(List.of(), List.of(),
            new ai.epic.villagers.api.VillagerStanding(Set.of(), Set.of(this.baker.resident().identityId()), Set.of(), Set.of())));
        this.tick(1L, Set.of(), this.baker, this.mason);
        assertTrue(this.core.navigation.submissions.isEmpty(), "the mason dislikes the baker, so the baker does not call");
    }

    @Test
    void aWalkOutGoesToTheFarthestFeatureAndStandsThere() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 40, 64, 0)), 0L);
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(), List.of(VillagerPastime.WALKING_OUT)));
        this.tick(1L, Set.of(), this.baker);
        assertEquals(40.5D, this.core.navigation.submissions.getFirst().target().x(), 0.01D);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getFirst());
        this.tick(2L, Set.of(), this.baker);
        assertEquals(Set.of(this.baker.actorId()), this.leisure.activeActorIds(), "it stands there a while");
        this.tick(2L + VillagerLeisure.DWELL_TICKS, Set.of(), this.baker);
        assertTrue(this.leisure.activeActorIds().isEmpty());
    }

    @Test
    void aWalkOutGoesNowhereOffTheVillagesLevelOrAcrossAValley() {
        // Minds, as director, 2026-11-15: a walk-out to a goal twelve below his mountain village took the miner Quentin off
        // it, and he died of a fall.
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 14, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 40, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 0, 58, 20)), 0L);
        this.tops.put("0,20", 57);
        // A valley twenty deep between the baker and the far chest.
        for (int x = 26; x <= 32; x++) {
            this.tops.put(x + ",0", 43);
        }
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(), List.of(VillagerPastime.WALKING_OUT)));
        this.tick(1L, Set.of(), this.baker);
        assertEquals(14.5D, this.core.navigation.submissions.getFirst().target().x(), 0.01D,
            "not the far chest across the valley, nor the table six below the village: the well at its level");

        this.tops.clear();
        this.tops.put("12,0", 30);
        final VillagerLeisure blind = this.leisure;
        assertTrue(!blind.level(this.baker, new Location(this.world.world(), 14.5D, 64.0D, 0.5D)), "a column off the level on the way refuses it");
    }

    @Test
    void anOutingStartsFromUnderAHighRoofAndStillNotAcrossAPit() {
        // Live 2026-11-29 on the test server: the ground was read as the sky's highest block, so from under any roof five above the
        // village's height every outing's goal was refused, as every stroll's stop was.
        final Location goal = new Location(this.world.world(), 16.5D, 64.0D, 0.5D);
        for (int x = 9; x <= 12; x++) {
            for (int z = -1; z <= 1; z++) {
                this.roofs.put(x + "," + z, 70);
            }
        }
        assertTrue(this.leisure.level(this.baker, goal), "a roof six above the floor, over the baker and the way out, is no ground");
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 16, 64, 0)), 0L);
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(), List.of(VillagerPastime.WALKING_OUT)));
        this.tick(1L, Set.of(), this.baker);
        assertEquals(16.5D, this.core.navigation.submissions.getFirst().target().x(), 0.01D, "and it walks out from under it");
        this.tops.put("14,0", 30);
        assertTrue(!this.leisure.level(this.baker, goal), "a pit on the way still refuses it");
    }

    @Test
    void noWalkEndsBesideAPondTooDeepToStandIn() {
        // Minds, as director, 2026-11-15: three residents escaped drowning at Sandwall's pond, and Georgia drowned below
        // Stonewatch.
        final Location goal = new Location(this.world.world(), 14.5D, 64.0D, 0.5D);
        assertTrue(this.leisure.level(this.baker, goal), "dry ground all round: the goal stands");
        this.water.add("15,1");
        assertTrue(!this.leisure.level(this.baker, goal), "a pond at the goal's corner, water on water: no walk ends there");
        this.water.clear();
        this.water.add("16,0");
        assertTrue(this.leisure.level(this.baker, goal), "two blocks off is no longer beside it");
    }

    @Test
    void anOutingEndsTheMomentItsResidentLeavesTheVillagesHeight() {
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(this.mason.resident().identityId()), List.of()));
        this.tick(1L, Set.of(), this.baker, this.mason);
        assertEquals(Set.of(this.baker.actorId()), this.leisure.activeActorIds());
        final VillagerResidentView below = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(), this.baker.world(),
            new Location(this.world.world(), 12.5D, 64.0D - VillagerLevelWay.OFF_LEVEL_BLOCKS - 1, 0.5D), this.baker.phase(),
            false, this.baker.villageKey(), this.baker.villageCenter());
        final VillagerResidentView slightly = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(), this.baker.world(),
            new Location(this.world.world(), 12.5D, 64.0D - VillagerLevelWay.OFF_LEVEL_BLOCKS, 0.5D), this.baker.phase(),
            false, this.baker.villageKey(), this.baker.villageCenter());
        this.tick(2L, Set.of(), slightly, this.mason);
        assertEquals(Set.of(this.baker.actorId()), this.leisure.activeActorIds(), "six below: still within the outing's level");
        this.tick(3L, Set.of(), below, this.mason);
        assertTrue(this.leisure.activeActorIds().isEmpty(), "seven below the village: the outing ends at once, well inside twelve");
        assertEquals(1, this.core.navigation.cancelled.size(), "and its walk is cancelled in Core");
    }

    @Test
    void aBusyOrSleepingResidentGoesOutNotAndAClaimCancelsAnOuting() {
        this.relations.put(this.baker.resident().identityId(), VillagerRelations.of(List.of(this.mason.resident().identityId()), List.of()));
        this.tick(1L, Set.of(this.baker.actorId()), this.baker, this.mason);
        this.tick(1L + VillagerLeisure.CHECK_PERIOD_TICKS, Set.of(), VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.SLEEPING, false),
            this.mason);
        assertTrue(this.core.navigation.submissions.isEmpty());
        this.tick(1L + 2L * VillagerLeisure.CHECK_PERIOD_TICKS, Set.of(), this.baker, this.mason);
        assertEquals(1, this.core.navigation.submissions.size());
        assertTrue(this.leisure.preempt(this.baker.actorId(), 500L));
        assertEquals(1, this.core.navigation.cancelled.size(), "another owner's claim cancels the walk in Core");
    }
}
