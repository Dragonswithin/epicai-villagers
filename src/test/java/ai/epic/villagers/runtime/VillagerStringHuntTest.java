package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/** Checks that directed string hunts respect prior work and release only their original engagement. */
final class VillagerStringHuntTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerResidentView guard = VillagerResidentViews.view(new VillagerWorldFixture(), 0, "guard",
        VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
    private final UUID spider = UUID.randomUUID();
    private final VillagerStringHunt hunt = new VillagerStringHunt(this.core.control, this.core.perception,
        this.core.inventory, Logger.getLogger("test"));

    @Test
    void aGuardStartsHuntingAfterAnExistingErrandClears() {
        prepareHunt();
        final var guardId = this.guard.actorId();

        this.hunt.tick(1, VillagerResidentViews.capture(1, this.guard),
            view -> true, Set.of(), Set.of(guardId), Set.of());
        assertTrue(this.core.control.engagements.isEmpty());
        assertTrue(this.hunt.activeActorIds().isEmpty());

        this.core.perception.sceneTick = 101L;
        this.hunt.tick(101, VillagerResidentViews.capture(101, this.guard),
            view -> true, Set.of(), Set.of(), Set.of());
        assertEquals(this.spider, this.core.control.engagements.get(guardId));
        assertEquals(Set.of(guardId), this.hunt.activeActorIds());
    }

    @Test
    void higherPriorityWorkReleasesTheOriginalFight() {
        startHunt();

        assertTrue(this.hunt.preempt(this.guard.actorId(), 2));
        assertEquals(List.of(this.guard.actorId()), this.core.control.disengaged);
        assertTrue(this.hunt.activeActorIds().isEmpty());
    }

    @Test
    void aClearedMaterialNeedStopsTheOriginalDirectedHunt() {
        startHunt();

        this.hunt.tick(2L, VillagerResidentViews.capture(2L, this.guard),
            view -> VillagerRuntimeHost.needsGatheredString(false, false, 0), Set.of(), Set.of(), Set.of());

        assertEquals(List.of(this.guard.actorId()), this.core.control.disengaged);
        assertTrue(this.hunt.activeActorIds().isEmpty());
        assertTrue(this.core.control.engagements.isEmpty());
    }

    @Test
    void cancellingTheHuntLeavesAReplacementDefensiveFightAgainstTheSameSpider() {
        startHunt();
        this.core.control.directedEngagements = false;

        assertTrue(this.hunt.preempt(this.guard.actorId(), 2));
        assertTrue(this.core.control.disengaged.isEmpty());
        assertEquals(this.spider, this.core.control.engagements.get(this.guard.actorId()));
        assertTrue(this.hunt.activeActorIds().isEmpty());
    }

    @Test
    void aDirectedStringHuntDoesNotReportItsOwnDefenceAlarm() {
        startHunt();
        final var huntEpisode = new VillagerReflexEpisodes.Episode(ReflexEpisodeKind.GUARD_ENGAGEMENT,
            Optional.of(this.spider.toString()), 1L);
        final var flight = new VillagerReflexEpisodes.Episode(ReflexEpisodeKind.THREAT_FLIGHT,
            Optional.of(UUID.randomUUID().toString()), 2L);
        final var response = new VillagerGuardResponseCoordinator(this.core.control, this.core.actors,
            new VillagerThreatWatch(this.core.perception, (player, village) -> false), (threat, village) -> true);
        response.ignoreThreatEpisode(this.hunt::ownsEpisode);
        final var capture = VillagerResidentViews.capture(1L, this.guard);
        final var fighting = Map.of(this.guard.actorId(), List.of(huntEpisode));

        assertTrue(response.tick(1L, capture, fighting, Set.of()).villages().isEmpty(), "no alarm source from the hunt itself");
        assertFalse(this.hunt.ownsEpisode(this.guard.actorId(), flight), "own hunt never hides a genuine flight");
        assertEquals(Set.of(this.guard.actorId()), this.hunt.activeActorIds());
        this.core.control.directedEngagements = false;
        assertFalse(response.tick(2L, capture, fighting, Set.of()).villages().isEmpty(),
            "the replacement defence against the same spider remains visible");
    }

    @Test
    void theHuntContinuesThroughItsOwnEpisodeAndYieldsToAnotherOwner() {
        startHunt();
        final var capture = VillagerResidentViews.capture(2, this.guard);
        final var own = new VillagerReflexEpisodes.Episode(ReflexEpisodeKind.GUARD_ENGAGEMENT,
            Optional.of(this.spider.toString()), 1L);
        final var recovery = new VillagerReflexEpisodes.Episode(ReflexEpisodeKind.HARM_EGRESS,
            Optional.empty(), 3L);
        final var guardId = this.guard.actorId();

        this.hunt.tick(2, capture, view -> true, Set.of(), this.hunt.otherReflexOwners(Map.of(guardId, List.of(own))), Set.of());
        assertEquals(Set.of(guardId), this.hunt.activeActorIds());
        this.hunt.tick(3, capture, view -> true, Set.of(),
            this.hunt.otherReflexOwners(Map.of(guardId, List.of(own, recovery))), Set.of());
        assertTrue(this.hunt.activeActorIds().isEmpty());
        assertEquals(List.of(guardId), this.core.control.disengaged);
    }

    private void prepareHunt() {
        this.core.control.reportEngagements = true;
        this.core.inventory.carry(this.guard.actorId(), "minecraft:wooden_sword", 1);
        this.core.perception.scenes.put(this.guard.actorId(), List.of(
            FakePerception.entity(this.spider, "minecraft:spider", true, 1.5, 0.5)));
    }

    private void startHunt() {
        prepareHunt();
        this.hunt.tick(1, VillagerResidentViews.capture(1, this.guard), view -> true, Set.of(), Set.of(), Set.of());

        assertEquals(this.spider, this.core.control.engagements.get(this.guard.actorId()));
        assertEquals(Set.of(this.guard.actorId()), this.hunt.activeActorIds());
    }
}
