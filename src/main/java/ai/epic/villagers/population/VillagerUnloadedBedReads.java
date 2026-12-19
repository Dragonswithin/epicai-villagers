package ai.epic.villagers.population;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.BlockKeyFact;
import ai.epic.core.api.world.BlockKeyRead;
import ai.epic.core.api.world.BlockKeyReadId;
import ai.epic.core.api.world.BlockKeyReadRequest;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Tells {@link VillagerReplacementCoordinator} whether the bed of a waiting replacement still stands when the bed's
 * chunk is not loaded, read through Core's block-key read ({@link WorldSurveyService#readBlocks}, Core API 3.3), which
 * loads and generates nothing (Minds, as director, 2026-11-14, of Estelle's bed at 775, which nobody stood near: the
 * coordinator then asks Core for the body there with Core's own chunk tickets, and must not ask where Core would
 * generate land).
 *
 * <p>{@link #bed} submits one read of the bed's head cell and answers {@link Verdict#READING} until Core completes it
 * on a later pass; a completed read answers {@link Verdict#BED}, {@link Verdict#NOT_BED} or {@link Verdict#UNREAD} (a
 * chunk with no usable save, or a read Core failed), and a refused submission or a lost read answers
 * {@link Verdict#REFUSED} with Core's code and is tried again on the next pass. A completed answer is kept for
 * {@link #ANSWER_MILLIS}, so a bed is read about once a village dawn and not on every pass. Only the bed block is
 * read: whether the bed lies too deep under its column's top for a village home is not, since that needs the whole
 * column; the bed was held to that rule when it was first given a resident. Memory only. Server-thread only.</p>
 */
final class VillagerUnloadedBedReads {
    /** How long a completed read of a bed answers for it. */
    static final long ANSWER_MILLIS = 600_000L;

    /** What a read found at a bed. */
    enum Verdict {
        /** Core is still reading. */
        READING,
        /** A bed stands there. */
        BED,
        /** Another block stands there. */
        NOT_BED,
        /** Core could not read the cell without loading or generating its chunk. */
        UNREAD,
        /** Core refused the read or lost it; asked again on the next pass. */
        REFUSED
    }

    /**
     * One answer.
     *
     * @param verdict what was found
     * @param detail Core's code and words, or the block found, for the coordinator's line
     */
    record Answer(Verdict verdict, String detail) {
        Answer {
            Objects.requireNonNull(verdict, "verdict");
            Objects.requireNonNull(detail, "detail");
        }
    }

    private record Kept(Answer answer, long atMillis) {
    }

    private final WorldSurveyService survey;
    private final LongSupplier clock;
    private final Map<String, BlockKeyReadId> reading = new HashMap<>();
    private final Map<String, Kept> answered = new HashMap<>();

    /**
     * @param survey Core's world survey, whose block-key read this owner submits
     * @param clock wall clock in milliseconds, for how long an answer is kept
     */
    VillagerUnloadedBedReads(final WorldSurveyService survey, final LongSupplier clock) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Answers what stands at a bed, starting a read when there is none.
     *
     * @param owner the bed slot's owner key, which holds the bed head's world and cell
     * @return the answer, {@link Verdict#READING} while Core reads
     */
    Answer bed(final VillageBedOwnerKey owner) {
        final String slot = owner.bedSlotKey();
        final long now = this.clock.getAsLong();
        final Kept kept = this.answered.get(slot);
        if (kept != null && now - kept.atMillis() < ANSWER_MILLIS) {
            return kept.answer();
        }
        final BlockKeyReadId id = this.reading.get(slot);
        if (id == null) {
            final ApiResult<BlockKeyReadId> submitted = this.survey.readBlocks(new BlockKeyReadRequest(
                VillagerOwnership.PLUGIN_KEY, owner.worldUuid(),
                List.of(new BlockCoordinate(owner.bedX(), owner.bedY(), owner.bedZ()))
            ));
            if (submitted.outcome() != ApiOutcome.ACCEPTED && !submitted.succeeded()) {
                return new Answer(Verdict.REFUSED, submitted.code() + " " + submitted.message());
            }
            this.reading.put(slot, submitted.value().orElseThrow());
            return new Answer(Verdict.READING, "reading");
        }
        final ApiResult<BlockKeyRead> read = this.survey.blockKeyRead(id);
        if (!read.succeeded()) {
            this.reading.remove(slot);
            return new Answer(Verdict.REFUSED, read.code() + " " + read.message());
        }
        final BlockKeyRead result = read.value().orElseThrow();
        if (result.state() == GroundReadState.READING) {
            return new Answer(Verdict.READING, "reading");
        }
        this.reading.remove(slot);
        final Answer answer = result.state() == GroundReadState.FAILED
            ? new Answer(Verdict.UNREAD, "Core's read failed: " + result.detail())
            : verdictOf(result.blocks());
        this.answered.put(slot, new Kept(answer, now));
        return answer;
    }

    /**
     * Forgets a bed's read and answer, once its replacement has come or its debt is gone.
     *
     * @param bedSlotKey the bed slot
     */
    void forget(final String bedSlotKey) {
        this.reading.remove(bedSlotKey);
        this.answered.remove(bedSlotKey);
    }

    /** Forgets every read and answer. */
    void clear() {
        this.reading.clear();
        this.answered.clear();
    }

    private static Answer verdictOf(final List<BlockKeyFact> blocks) {
        if (blocks.isEmpty() || blocks.getFirst().source() == GroundReadSource.UNREAD
            || blocks.getFirst().blockKey().isEmpty()) {
            return new Answer(Verdict.UNREAD, "its chunk has no usable save");
        }
        final String key = blocks.getFirst().blockKey().orElseThrow();
        return VillagerBedBlocks.isBedKey(key)
            ? new Answer(Verdict.BED, key + " read from " + blocks.getFirst().source().name().toLowerCase(java.util.Locale.ROOT))
            : new Answer(Verdict.NOT_BED, key + " stands there");
    }
}
