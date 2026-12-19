package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRequestRegistry}'s listeners: a listener that fails, by an exception or by a
 * linkage error such as a consumer plugin unloaded while the server runs leaves behind, neither stops the request's
 * end nor keeps the other listeners from hearing it.
 */
final class VillagerRequestRegistryTest {
    @Test
    void aFailingListenerOrOneWhoseClassesAreGoneLeavesTheEndAndTheOthersAlone() {
        final Logger quiet = Logger.getLogger("test.request-registry");
        quiet.setUseParentHandlers(false);
        final VillagerRequestRegistry registry = new VillagerRequestRegistry(quiet);
        registry.subscribe(status -> {
            throw new NoClassDefFoundError("ai/epic/minds/Gone");
        });
        registry.subscribe(status -> {
            throw new IllegalStateException("listener fault");
        });
        final List<VillagerRequestStatus> heard = new ArrayList<>();
        registry.subscribe(heard::add);
        final VillagerRequestStatus accepted = registry.accept(new VillagerResidentRequest(
            new PluginKey("epicai-minds"), ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), new VillagerRequestAction.Stay(), 20), 1L);

        final VillagerRequestStatus ended =
            registry.end(accepted.requestId(), VillagerRequestState.EXPIRED, "expired", 21L).orElseThrow();

        assertEquals(VillagerRequestState.EXPIRED, ended.state());
        assertEquals(List.of(ended), heard);
        assertEquals(Optional.of(ended), registry.status(accepted.requestId()));
    }
}
