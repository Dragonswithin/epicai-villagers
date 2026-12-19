package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerLiteralWarning;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerWarningDelivery;
import ai.epic.villagers.api.VillagerWarningPresenter;
import ai.epic.villagers.api.VillagerWarningService;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/** Owns one optional presenter and the synchronous acknowledgement/fallback boundary. */
public final class VillagerWarningPresentations implements VillagerWarningService {
    private final Function<ActorId, Optional<VillagerResidentProfile>> profiles;
    private final Predicate<UUID> online;
    private final BooleanSupplier serverThread;
    private final AtomicReference<OwnedRegistration> current = new AtomicReference<>();
    private volatile boolean stopped;

    /**
     * @param profiles current roster profile lookup
     * @param online whether this exact recipient is online now
     * @param serverThread whether the call runs on the server thread
     */
    public VillagerWarningPresentations(final Function<ActorId, Optional<VillagerResidentProfile>> profiles,
        final Predicate<UUID> online, final BooleanSupplier serverThread) {
        this.profiles = Objects.requireNonNull(profiles, "profiles");
        this.online = Objects.requireNonNull(online, "online");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
    }

    @Override
    public ApiResult<Registration> register(final PluginKey holder, final VillagerWarningPresenter presenter) {
        if (!this.serverThread.getAsBoolean()) {
            return failure(ApiOutcome.UNAVAILABLE, "server_thread_required");
        }
        if (holder == null || presenter == null) { return failure(ApiOutcome.INVALID, "presenter_arguments_required"); }
        if (!HOLDER.equals(holder)) { return failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed"); }
        if (this.stopped) { return failure(ApiOutcome.UNAVAILABLE, "warning_presenter_stopped"); }
        final OwnedRegistration next = new OwnedRegistration(presenter);
        if (!this.current.compareAndSet(null, next)) { return failure(ApiOutcome.CONFLICT, "warning_presenter_registered"); }
        return ApiResult.success(next);
    }

    /**
     * Attempts only one immediate private presentation. False leaves the existing literal fallback
     * with the caller. Acknowledgement survives a formatter error after the successful send.
     * @param actor warning speaker
     * @param expectedIdentity character actually witnessed by the warning policy
     * @param listener exact offender
     * @param text original literal
     * @return whether immediate delivery was acknowledged, never whether a viewer rendered it
     */
    public boolean present(final ActorId actor, final Optional<UUID> expectedIdentity, final UUID listener, final String text) {
        if (this.stopped || !this.serverThread.getAsBoolean()) { return false; }
        final OwnedRegistration active = this.current.get();
        if (active == null || expectedIdentity.isEmpty()) { return false; }
        final Receipt receipt = new Receipt();
        try {
            if (!this.online.test(listener)) { return false; }
            final var speaker = this.profiles.apply(actor).filter(profile -> profile.actorId().equals(actor)
                && expectedIdentity.orElseThrow().equals(profile.identityId()));
            if (speaker.isEmpty() || this.current.get() != active || this.stopped) { return false; }
            active.presenter.present(new VillagerLiteralWarning(speaker.orElseThrow(), listener, text), receipt);
        } catch (RuntimeException | LinkageError refused) {
            // This optional integration never breaks owner policy or suppresses the standalone fallback.
        } finally {
            receipt.open = false;
        }
        return receipt.delivered.get();
    }

    /** Withdraws an optional consumer that disabled; a later enable may register a fresh token. */
    public void consumerStopped() { this.current.set(null); }

    /** Invalidates the registration at plugin shutdown; no late service handle can reopen it. */
    public void stop() {
        this.stopped = true;
        this.current.set(null);
    }

    private static ApiResult<Registration> failure(final ApiOutcome outcome, final String code) {
        return ApiResult.failure(outcome, code, "The optional literal warning presenter could not be registered.");
    }

    private final class OwnedRegistration implements Registration {
        private final UUID id = UUID.randomUUID();
        private final VillagerWarningPresenter presenter;
        private OwnedRegistration(final VillagerWarningPresenter presenter) { this.presenter = presenter; }
        @Override public UUID id() { return this.id; }
        @Override public void close() { VillagerWarningPresentations.this.current.compareAndSet(this, null); }
    }

    private final class Receipt implements VillagerWarningDelivery {
        private final AtomicBoolean delivered = new AtomicBoolean();
        private volatile boolean open = true;
        @Override public boolean delivered() {
            return this.open && VillagerWarningPresentations.this.serverThread.getAsBoolean()
                && this.delivered.compareAndSet(false, true);
        }
    }
}
