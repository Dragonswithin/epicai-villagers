package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.BlockActivityId;
import ai.epic.core.api.world.BlockActivityRead;
import ai.epic.core.api.world.BlockActivityRequest;
import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Asks Core's block log whether any player changed blocks near a place lately, for the owners that may only break ground
 * nobody's record clears (Minds, as director, 2026-11-15: a fourth dirt pit, a new quarry site and a cave web are taken
 * only on the log's own answer; villagers-review asked for the one rule in one owner). It decides nothing: each caller
 * says what a {@link Answer} means for it, an ordinary dirt pit taking its site on {@link Answer#NO_ANSWER} as it did
 * before.
 *
 * <p>One ask follows one place ({@link #ask}, then {@link #follow} each pass): the read is submitted when Core's interval
 * allows ({@code readBlockActivity}, Core API 2.108, read off the server thread), asked again after
 * {@code block_activity_too_soon} or {@code block_activity_reads_saturated}, and followed until Core completes it or
 * {@link #WAIT_TICKS} pass. A complete read naming a player is {@link Answer#PLAYERS}; a complete read naming none is
 * {@link Answer#CLEAR}; any other refusal (no CoreProtect: {@code block_log_unavailable}), a failed read or one still
 * reading past the wait is {@link Answer#NO_ANSWER}, with the reason. One instance keeps one interval for its owner.
 * Server-thread only.</p>
 */
final class VillagerBlockLogAsk {
    /** How far round a place a player's doing counts, in blocks. */
    static final int RADIUS_BLOCKS = 15;
    /** How long ago a player's doing still counts. */
    static final Duration AGE = Duration.ofDays(30);
    /** How long a read is followed before it is taken as no answer, in ticks. */
    static final long WAIT_TICKS = 1_200L;

    /** What the log said, or that it is still being asked. */
    enum Answer {
        /** Not answered yet: ask again next pass. */
        WAITING,
        /** No player changed blocks near the place. */
        CLEAR,
        /** A player changed blocks near the place: {@link Result#player} names one. */
        PLAYERS,
        /** The log gave no answer: {@link Result#why} says why. */
        NO_ANSWER
    }

    /**
     * @param answer what the log said
     * @param why the reason, for a line
     * @param player a player the log named, for {@link Answer#PLAYERS}
     */
    record Result(Answer answer, String why, Optional<String> player) {
        static final Result WAITING = new Result(Answer.WAITING, "", Optional.empty());
    }

    /** One place being asked about. */
    static final class Ask {
        private final WorldPosition centre;
        private BlockActivityId read;
        private long askedTick;

        private Ask(final WorldPosition centre) {
            this.centre = centre;
        }
    }

    private final WorldSurveyService survey;
    private long nextReadTick = Long.MIN_VALUE;

    /** @param survey Core's world survey */
    VillagerBlockLogAsk(final WorldSurveyService survey) {
        this.survey = Objects.requireNonNull(survey, "survey");
    }

    /** @return a new ask about the blocks round a place */
    Ask ask(final WorldPosition centre) {
        return new Ask(Objects.requireNonNull(centre, "centre"));
    }

    /**
     * Submits or follows an ask.
     *
     * @param ask the ask
     * @param currentTick server tick
     * @return what the log said, or {@link Result#WAITING}
     */
    Result follow(final Ask ask, final long currentTick) {
        if (ask.read == null) {
            if (currentTick < this.nextReadTick) {
                return Result.WAITING;
            }
            final ApiResult<BlockActivityId> submitted = this.survey.readBlockActivity(new BlockActivityRequest(VillagerOwnership.PLUGIN_KEY,
                ask.centre, RADIUS_BLOCKS, AGE, 1));
            this.nextReadTick = currentTick + WorldSurveyService.BLOCK_ACTIVITY_INTERVAL_TICKS;
            if (submitted.value().isPresent()) {
                ask.read = submitted.value().orElseThrow();
                ask.askedTick = currentTick;
                return Result.WAITING;
            }
            if ("block_activity_too_soon".equals(submitted.code()) || "block_activity_reads_saturated".equals(submitted.code())) {
                return Result.WAITING;
            }
            return new Result(Answer.NO_ANSWER, "Core's block log was not read (" + submitted.code() + ")", Optional.empty());
        }
        final ApiResult<BlockActivityRead> read = this.survey.blockActivity(ask.read);
        final BlockActivityState state = read.value().map(BlockActivityRead::state).orElse(BlockActivityState.FAILED);
        if (state == BlockActivityState.READING && currentTick < ask.askedTick + WAIT_TICKS) {
            return Result.WAITING;
        }
        if (state != BlockActivityState.COMPLETE) {
            return new Result(Answer.NO_ANSWER, "Core's block log gave no answer ("
                + read.value().map(BlockActivityRead::detail).orElse(read.code()) + ")", Optional.empty());
        }
        return read.value().orElseThrow().players().isEmpty() ? new Result(Answer.CLEAR, "no player changed blocks near it", Optional.empty())
            : new Result(Answer.PLAYERS, "a player changed blocks near it",
                Optional.of(read.value().orElseThrow().players().getFirst().playerName()));
    }
}
