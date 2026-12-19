package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.population.VillagerDispositionStore;
import ai.epic.villagers.population.VillagerResidentRoster;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Public disposition service (Villagers API 2.5): checks the thread, the holder, that the character
 * is in the roster and that every value lies within 0.0 to 1.0, then reads or replaces the
 * character's set in the {@link VillagerDispositionStore} the behaviors read each pass. A refused
 * database write is logged and answered {@code UNAVAILABLE disposition_store_failed}, leaving the
 * stored set as it was.
 */
public final class DefaultVillagerDispositionService implements VillagerDispositionService {
    private final VillagerDispositionStore store;
    private final VillagerResidentRoster roster;
    private final BooleanSupplier serverThread;
    private final Logger logger;

    /**
     * Creates the service.
     *
     * @param store characters' stored dispositions
     * @param roster the durable roster, naming the characters that exist
     * @param serverThread reports whether the caller is on the server thread
     * @param logger where a failed write is reported
     */
    public DefaultVillagerDispositionService(
        final VillagerDispositionStore store,
        final VillagerResidentRoster roster,
        final BooleanSupplier serverThread,
        final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public ApiResult<VillagerDispositions> set(
        final PluginKey holder,
        final UUID identityId,
        final Map<VillagerDisposition, Double> values
    ) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (holder == null || identityId == null || values == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "disposition_arguments_required", "Holder, character and values are required.");
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only " + HOLDER.value() + " may set dispositions.");
        }
        if (!this.known(identityId)) {
            return notFound();
        }
        final VillagerDispositions dispositions;
        try {
            dispositions = new VillagerDispositions(identityId, values, Optional.of(holder));
        } catch (IllegalArgumentException | NullPointerException outOfRange) {
            return ApiResult.failure(ApiOutcome.INVALID, "disposition_out_of_range", "Every disposition lies within 0.0 and 1.0.");
        }
        try {
            this.store.set(dispositions);
        } catch (IOException failure) {
            this.logger.warning("Could not store dispositions for " + identityId + ": " + failure.getMessage());
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "disposition_store_failed", "The dispositions could not be stored.");
        }
        return ApiResult.success(this.store.of(identityId));
    }

    @Override
    public ApiResult<VillagerDispositions> get(final UUID identityId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (identityId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "identity_required", "A character identity is required.");
        }
        return this.known(identityId) ? ApiResult.success(this.store.of(identityId)) : notFound();
    }

    private boolean known(final UUID identityId) {
        return this.roster.all().stream().anyMatch(resident -> resident.identityId().equals(identityId));
    }

    private static <T> ApiResult<T> notFound() {
        return ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "No recorded character has that identity.");
    }

    private static <T> ApiResult<T> offThread() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers dispositions must be used on the server thread.");
    }
}
