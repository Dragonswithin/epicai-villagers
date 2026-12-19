package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import java.util.UUID;

/** One optional display-only warning presenter, never a dependency of standalone Villagers (5.2). */
public interface VillagerWarningService {
    /** Only the existing Minds integration may install its display presenter. */
    PluginKey HOLDER = VillagerDispositionService.HOLDER;

    /**
     * Registers one presenter on the server thread. A second registration conflicts until the
     * first closes; a closed old token cannot remove a later registration. No replay/backlog.
     * @param holder exact allowed plugin owner
     * @param presenter synchronous literal-warning presenter
     * @return owned registration, or typed invalid/unauthorized/off-thread/stopped/conflict refusal
     */
    ApiResult<Registration> register(PluginKey holder, VillagerWarningPresenter presenter);

    /** One owned registration; close is idempotent and safe from any thread. */
    interface Registration extends AutoCloseable {
        /** @return exact registration identity */
        UUID id();
        /** Stops future deliveries without affecting a newer registration. */
        @Override void close();
    }
}
