package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerSpeechService;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerResidentEncounters;
import ai.epic.villagers.runtime.VillagerSpeech;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Public speech service (Villagers API 2.10): Villagers' policy for a consumer's line over a
 * resident's head. It checks the thread, holder, text, duration and audience, then requires the
 * resident to be in an encounter of the runtime host's {@link VillagerResidentEncounters} or under
 * the caller's hold in the shared {@link VillagerEngagementRegistry}, and refuses while
 * {@link VillagerSpeech#warning} reports one of Villagers' own lines over it. It preserves the original captured UUID audience and hands it to {@link VillagerSpeech#relay}, which owns
 * the label until the line ends. The host's parts are resolved on each call because the service is
 * registered before the host exists. Server-thread only; it keeps no state of its own.
 */
public final class DefaultVillagerSpeechService implements VillagerSpeechService {
    private final VillagerEngagementRegistry engagements;
    private final Supplier<Optional<VillagerResidentEncounters>> encounters;
    private final Supplier<Optional<VillagerSpeech>> speech;
    private final LongSupplier serverTick;
    private final BooleanSupplier serverThread;

    /**
     * Creates the service.
     *
     * @param engagements conversation holds shared with the public engagement service
     * @param encounters the running host's encounters, empty while it is not running
     * @param speech the running host's speech owner, empty while it is not running
     * @param serverTick current server tick
     * @param serverThread reports whether the caller is on the server thread
     */
    public DefaultVillagerSpeechService(
        final VillagerEngagementRegistry engagements,
        final Supplier<Optional<VillagerResidentEncounters>> encounters,
        final Supplier<Optional<VillagerSpeech>> speech,
        final LongSupplier serverTick,
        final BooleanSupplier serverThread
    ) {
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.speech = Objects.requireNonNull(speech, "speech");
        this.serverTick = Objects.requireNonNull(serverTick, "serverTick");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
    }

    @Override
    public ApiResult<Long> say(
        final PluginKey holder, final ActorId actorId, final String text, final int ticks, final Set<UUID> audience
    ) {
        if (!this.serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers speech must be used on the server thread.");
        }
        if (holder == null || actorId == null || text == null || audience == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "speech_arguments_required", "Holder, resident, text and audience are required.");
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only " + HOLDER.value() + " may say lines.");
        }
        final String line = text.strip().replaceAll("\\s+", " ");
        if (line.isEmpty() || line.length() > MAX_TEXT_LENGTH) {
            return ApiResult.failure(ApiOutcome.INVALID, "text_out_of_range", "A line has 1 to " + MAX_TEXT_LENGTH + " characters.");
        }
        if (ticks < MIN_TICKS || ticks > MAX_TICKS) {
            return ApiResult.failure(ApiOutcome.INVALID, "duration_out_of_range", "A line shows for " + MIN_TICKS + " to " + MAX_TICKS + " ticks.");
        }
        final Set<UUID> capturedAudience;
        try { capturedAudience = Set.copyOf(audience); }
        catch (NullPointerException invalidAudience) {
            return ApiResult.failure(ApiOutcome.INVALID, "audience_out_of_range", "A captured audience needs non-null player UUIDs.");
        }
        if (capturedAudience.isEmpty()) {
            return ApiResult.failure(ApiOutcome.INVALID, "audience_required", "At least one player must be able to see the line.");
        }
        if (capturedAudience.size() > 1024) {
            return ApiResult.failure(ApiOutcome.INVALID, "audience_out_of_range", "A captured audience needs1..1024 player UUIDs.");
        }
        final Optional<VillagerResidentEncounters> running = this.encounters.get();
        final Optional<VillagerSpeech> voices = this.speech.get();
        if (running.isEmpty() || voices.isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime is not running.");
        }
        final boolean inEncounter = running.orElseThrow().activeActorIds().contains(actorId);
        final boolean heldByCaller = this.engagements.activeFor(actorId).filter(hold -> hold.holder().equals(holder)).isPresent();
        if (!inEncounter && !heldByCaller) {
            return ApiResult.failure(ApiOutcome.CONFLICT, "resident_not_in_talk", "That resident is in no encounter and under no hold of yours.");
        }
        if (voices.orElseThrow().warning(actorId)) {
            return ApiResult.failure(ApiOutcome.CONFLICT, "villagers_line_showing", "That resident is calling a warning.");
        }
        final long now = this.serverTick.getAsLong();
        final long untilTick = now + ticks;
        if (!voices.orElseThrow().relay(actorId, line, capturedAudience, ticks, now)) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "label_unavailable", "Core could not show a label over that resident.");
        }
        return ApiResult.success(untilTick);
    }
}
