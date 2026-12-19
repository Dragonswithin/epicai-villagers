package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerRelationsService;
import ai.epic.villagers.population.VillagerRelationsStore;
import ai.epic.villagers.population.VillagerResidentRoster;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Public relations service (Villagers API 3.3): checks the thread, the holder, that the character and each friend are in
 * the roster and that no character is its own friend, and since 3.8 that none stands in its own standing nor dislikes a
 * friend, then reads or replaces the character's row in the
 * {@link VillagerRelationsStore} the leisure pass reads. A refused database write is logged and answered
 * {@code UNAVAILABLE relations_store_failed}, leaving the stored set as it was. The bounds on friends and pastimes are the
 * {@link VillagerRelations} record's own.
 */
public final class DefaultVillagerRelationsService implements VillagerRelationsService {
    private final VillagerRelationsStore store;
    private final VillagerResidentRoster roster;
    private final BooleanSupplier serverThread;
    private final Logger logger;

    /**
     * @param store characters' stored relations
     * @param roster the durable roster, naming the characters that exist
     * @param serverThread reports whether the caller is on the server thread
     * @param logger where a failed write is reported
     */
    public DefaultVillagerRelationsService(
        final VillagerRelationsStore store, final VillagerResidentRoster roster, final BooleanSupplier serverThread, final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public ApiResult<VillagerRelations> set(final PluginKey holder, final UUID identityId, final VillagerRelations relations) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (holder == null || identityId == null || relations == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "relations_arguments_required", "Holder, character and relations are required.");
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only " + HOLDER.value() + " may set relations.");
        }
        if (!this.known(identityId)) {
            return notFound();
        }
        if (relations.friends().contains(identityId)) {
            return ApiResult.failure(ApiOutcome.INVALID, "friend_is_self", "A character is not its own friend.");
        }
        if (relations.standing().likedResidents().contains(identityId) || relations.standing().dislikedResidents().contains(identityId)) {
            return ApiResult.failure(ApiOutcome.INVALID, "standing_is_self", "A character neither likes nor dislikes itself.");
        }
        if (relations.friends().stream().anyMatch(relations.standing().dislikedResidents()::contains)) {
            return ApiResult.failure(ApiOutcome.INVALID, "friend_disliked", "A character does not dislike a friend.");
        }
        if (!relations.friends().stream().allMatch(this::known)) {
            return ApiResult.failure(ApiOutcome.INVALID, "friend_not_found", "Every friend is a recorded character.");
        }
        try {
            this.store.set(identityId, relations, holder);
        } catch (IOException failure) {
            this.logger.warning("Could not store relations for " + identityId + ": " + failure.getMessage());
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "relations_store_failed", "The relations could not be stored.");
        }
        return ApiResult.success(this.store.of(identityId));
    }

    @Override
    public ApiResult<VillagerRelations> get(final UUID identityId) {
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
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers relations must be used on the server thread.");
    }
}
