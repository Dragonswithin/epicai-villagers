package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.PlayerBlockActivity;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.FakeSurvey;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerBlockLogAsk}, the one rule behind a fourth dirt pit, a new quarry site and a cave web: an ask is
 * clear only on a complete read naming nobody; a player named is {@code PLAYERS}; no CoreProtect, a failed read or one
 * still reading past the wait is {@code NO_ANSWER}; Core's interval and a busy log are waited out.
 */
final class VillagerBlockLogAskTest {
    private final FakeSurvey survey = new FakeSurvey();
    private final VillagerBlockLogAsk log = new VillagerBlockLogAsk(this.survey);
    private final WorldPosition here = new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 0.5D, 64.0D, 0.5D, 0.0F, 0.0F);

    @Test
    void clearPlayersAndNoAnswer() {
        VillagerBlockLogAsk.Ask ask = this.log.ask(this.here);
        assertEquals(VillagerBlockLogAsk.Answer.WAITING, this.log.follow(ask, 0L).answer(), "submitted");
        assertEquals(VillagerBlockLogAsk.Answer.CLEAR, this.log.follow(ask, 1L).answer());
        assertEquals(VillagerBlockLogAsk.RADIUS_BLOCKS, this.survey.activityRequests.getFirst().radiusBlocks());

        this.survey.activityPlayers = List.of(new PlayerBlockActivity("Sam", 12, 3, List.of("minecraft:oak_planks"), 0.0D, 64.0D, 0.0D,
            Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        ask = this.log.ask(this.here);
        this.log.follow(ask, WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS);
        final VillagerBlockLogAsk.Result players = this.log.follow(ask, WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS + 1L);
        assertEquals(VillagerBlockLogAsk.Answer.PLAYERS, players.answer());
        assertEquals(Optional.of("Sam"), players.player());

        this.survey.activityPlayers = List.of();
        this.survey.activityState = BlockActivityState.READING;
        ask = this.log.ask(this.here);
        final long start = 2 * WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS;
        this.log.follow(ask, start);
        assertEquals(VillagerBlockLogAsk.Answer.WAITING, this.log.follow(ask, start + 1L).answer(), "still reading");
        assertEquals(VillagerBlockLogAsk.Answer.NO_ANSWER, this.log.follow(ask, start + VillagerBlockLogAsk.WAIT_TICKS).answer(),
            "reading past the wait");

        this.survey.activityState = BlockActivityState.COMPLETE;
        this.survey.activityRefusal = "block_activity_too_soon";
        ask = this.log.ask(this.here);
        assertEquals(VillagerBlockLogAsk.Answer.WAITING, this.log.follow(ask, 10 * WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS).answer(),
            "too soon is asked again");
        this.survey.activityRefusal = "block_log_unavailable";
        assertEquals(VillagerBlockLogAsk.Answer.NO_ANSWER, this.log.follow(ask, 20 * WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS).answer(),
            "no CoreProtect");
    }
}
