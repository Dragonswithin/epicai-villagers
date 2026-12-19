package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Predicate;

/**
 * Private found-property inbox for the original player. The authorized Minds presenter may show
 * a return choice without starting a conversation. Villagers retains the original association and
 * Core alone releases the protected native item. Calls are confined to the server thread.
 */
public interface VillagerFoundPropertyService {
    /** Returns this player's confirmed held items and requested returns, in stable discovery order. */
    ApiResult<List<VillagerFoundItem>> pending(PluginKey holder, UUID player);

    /** Requests release for this authenticated player and original claim. RETURNED confirms physical release at their feet. */
    CompletionStage<ApiResult<VillagerFoundItem>> returnToPlayer(PluginKey holder, UUID player, UUID claim);

    /** Registers the optional private presenter. Return true only after sending to this exact player. Close on unload. */
    ApiResult<AutoCloseable> register(PluginKey holder, Predicate<VillagerFoundItem> presenter);
}
