package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVillageDescription;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.population.VillagerVillageNameStore;
import ai.epic.villagers.runtime.VillagerVillageDescriptions;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Public village service (Villagers API 2.14; since 2.15 it also answers which travelling traders
 * are in a village and a trader's trip, from the runtime's {@code VillagerTravellingTraders}): checks the thread, the holder, that recorded
 * residents live under the village key, and that a name is 1 to
 * {@link VillagerVillageService#MAX_NAME_LENGTH} characters of plain text, then reads or replaces
 * the name in the {@link VillagerVillageNameStore} and tells the event publisher ({@code named}).
 * A refused database write is logged and answered {@code UNAVAILABLE village_name_store_failed},
 * leaving the stored name as it was.
 *
 * <p>Descriptions come from the runtime's {@link VillagerVillageDescriptions}, resolved on each
 * call because the host is composed after this service is registered and is absent while it failed
 * to start; the village's recorded residents are passed along from the roster's profiles.</p>
 */
public final class DefaultVillagerVillageService implements VillagerVillageService {
    private final VillagerVillageNameStore store;
    private final VillagerResidentProfiles profiles;
    private final Supplier<Optional<VillagerVillageDescriptions>> descriptions;
    private final BiConsumer<String, Optional<String>> named;
    private final Supplier<Optional<ai.epic.villagers.runtime.VillagerTravellingTraders>> traders;
    private final BooleanSupplier serverThread;
    private final Logger logger;

    /**
     * Creates the service.
     *
     * @param store villages' stored names
     * @param profiles the roster's residents with their village keys, naming the villages that exist
     * @param descriptions the runtime's description builder, empty until the host is running
     * @param named told of each name set or cleared, to publish the village event
     * @param traders the runtime's travelling traders, empty until the host is running
     * @param serverThread reports whether the caller is on the server thread
     * @param logger where a failed write is reported
     */
    public DefaultVillagerVillageService(
        final VillagerVillageNameStore store,
        final VillagerResidentProfiles profiles,
        final Supplier<Optional<VillagerVillageDescriptions>> descriptions,
        final BiConsumer<String, Optional<String>> named,
        final Supplier<Optional<ai.epic.villagers.runtime.VillagerTravellingTraders>> traders,
        final BooleanSupplier serverThread,
        final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.descriptions = Objects.requireNonNull(descriptions, "descriptions");
        this.named = Objects.requireNonNull(named, "named");
        this.traders = Objects.requireNonNull(traders, "traders");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public ApiResult<Optional<String>> setName(final PluginKey holder, final String villageKey, final Optional<String> name) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (holder == null || villageKey == null || name == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "village_name_arguments_required", "Holder, village and name are required.");
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only " + HOLDER.value() + " may name villages.");
        }
        if (villageKey.isBlank()) {
            return blank();
        }
        if (this.residentsOf(villageKey).isEmpty()) {
            return notFound();
        }
        final Optional<String> trimmed = name.map(String::trim);
        if (trimmed.isPresent() && !plain(trimmed.orElseThrow())) {
            return ApiResult.failure(ApiOutcome.INVALID, "name_out_of_range", "A village name is 1 to " + MAX_NAME_LENGTH
                + " characters of plain text.");
        }
        if (trimmed.equals(this.store.name(villageKey))) {
            return ApiResult.success(trimmed);
        }
        try {
            this.store.set(villageKey, trimmed, holder);
        } catch (IOException failure) {
            this.logger.warning("Could not store the name of village " + villageKey + ": " + failure.getMessage());
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "village_name_store_failed", "The village name could not be stored.");
        }
        this.named.accept(villageKey, trimmed);
        return ApiResult.success(trimmed);
    }

    @Override
    public ApiResult<Optional<String>> name(final String villageKey) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (villageKey == null || villageKey.isBlank()) {
            return blank();
        }
        return this.residentsOf(villageKey).isEmpty() ? notFound() : ApiResult.success(this.store.name(villageKey));
    }

    @Override
    public ApiResult<VillagerVillageDescription> description(final String villageKey) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (villageKey == null || villageKey.isBlank()) {
            return blank();
        }
        final List<VillagerResidentProfile> residents = this.residentsOf(villageKey);
        if (residents.isEmpty()) {
            return notFound();
        }
        return this.descriptions.get().map(builder -> builder.describe(villageKey, residents, this.profiles.all())).orElseGet(() -> ApiResult.failure(
            ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime host has not started."
        ));
    }

    @Override
    public ApiResult<List<ai.epic.villagers.api.VillagerVisit>> visitors(final String villageKey) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (villageKey == null || villageKey.isBlank()) {
            return blank();
        }
        if (this.residentsOf(villageKey).isEmpty()) {
            return notFound();
        }
        return this.traders.get().map(found -> ApiResult.success(found.visitorsOf(villageKey))).orElseGet(DefaultVillagerVillageService::notStarted);
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerVisit> visit(final java.util.UUID identityId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (identityId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "identity_required", "A character's identity is required.");
        }
        return this.traders.get().map(found -> found.visit(identityId).map(ApiResult::success).orElseGet(() -> ApiResult.failure(
            ApiOutcome.NOT_FOUND, "visit_not_found", "That character has made no trading trip since the server started."
        ))).orElseGet(DefaultVillagerVillageService::notStarted);
    }

    private static <T> ApiResult<T> notStarted() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime host has not started.");
    }

    /**
     * Whether a trimmed name may be stored.
     *
     * @param name the name after trimming
     * @return true for 1 to {@link VillagerVillageService#MAX_NAME_LENGTH} characters with no control
     *     character, line or paragraph separator among them
     */
    static boolean plain(final String name) {
        return !name.isEmpty() && name.length() <= MAX_NAME_LENGTH && name.codePoints().noneMatch(point ->
            Character.isISOControl(point) || Character.getType(point) == Character.LINE_SEPARATOR
                || Character.getType(point) == Character.PARAGRAPH_SEPARATOR || Character.getType(point) == Character.FORMAT);
    }

    private List<VillagerResidentProfile> residentsOf(final String villageKey) {
        return this.profiles.all().stream().filter(profile -> profile.villageKey().equals(villageKey)).toList();
    }

    private static <T> ApiResult<T> blank() {
        return ApiResult.failure(ApiOutcome.INVALID, "village_required", "A village key is required.");
    }

    private static <T> ApiResult<T> notFound() {
        return ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "No recorded resident lives in that village.");
    }

    private static <T> ApiResult<T> offThread() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers villages must be used on the server thread.");
    }
}
