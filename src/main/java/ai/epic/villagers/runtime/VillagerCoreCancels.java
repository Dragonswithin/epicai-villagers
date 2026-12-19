package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferState;
import ai.epic.core.api.inventory.ContainerTransferStatus;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.CraftState;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Optional;
import java.util.UUID;

/**
 * Cancels a Core request Villagers submitted for a resident when another owner, such as a
 * conversation hold, takes the resident (pickups, container transfers, crafts and entity
 * interactions since Core API 2.104; world actions since 2.102), and says whether the resident is
 * free at once.
 *
 * <p>Each inventory and interaction method returns true only when Core reports the request stopped
 * now: the status the cancel returns is a failed or cancelled terminal (detail {@code cancelled}, or a failure Core recorded just
 * before). Anything else leaves the request to finish as before the cancels existed: Core answering
 * {@code CONFLICT <family>_committing} once hands are on, a request Core already completed (its end
 * event still settles it for the owner), or one Core no longer knows. The caller then forgets the
 * request's outcome and frees the resident without any penalty: a cancelled end is never an
 * approach failure or a missed step. The body stays held under Villagers' control until its next
 * owner moves it. Server-thread only, as Core's services are.</p>
 */
final class VillagerCoreCancels {
    private VillagerCoreCancels() {
    }

    /**
     * @param inventory Core inventory
     * @param requestId the pickup Villagers submitted
     * @return true when the pickup stopped now
     */
    static boolean pickup(final InventoryService inventory, final UUID requestId) {
        return stopped(inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, new PickupRequestId(requestId)),
            status -> status.state() == PickupState.CANCELLED || status.state() == PickupState.FAILED);
    }

    /**
     * @param inventory Core inventory
     * @param requestId the container transfer Villagers submitted
     * @return true when the transfer stopped now
     */
    static boolean transfer(final InventoryService inventory, final UUID requestId) {
        return stopped(inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, new ContainerTransferRequestId(requestId)),
            status -> status.state() == ContainerTransferState.FAILED);
    }

    /** Requests cancellation and returns only terminal evidence for this exact resident and deposit. */
    static Optional<ContainerTransferStatus> terminalTransfer(final InventoryService inventory, final ActorId actor,
                                                              final UUID requestId) {
        final var original = new ContainerTransferRequestId(requestId);
        return inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, original).value()
            .filter(status -> status.requestId().equals(original) && status.actorId().equals(actor))
            .filter(status -> status.state() == ContainerTransferState.FAILED || status.state() == ContainerTransferState.COMPLETED);
    }

    /**
     * @param inventory Core inventory
     * @param requestId the craft Villagers submitted
     * @return true when the craft stopped now
     */
    static boolean craft(final InventoryService inventory, final UUID requestId) {
        return stopped(inventory.cancelCraft(VillagerOwnership.PLUGIN_KEY, new CraftRequestId(requestId)),
            status -> status.state() == CraftState.FAILED);
    }

    /**
     * @param control Core control
     * @param requestId the entity interaction Villagers submitted
     * @return true when the interaction stopped now
     */
    static boolean interaction(final ControlService control, final UUID requestId) {
        return stopped(control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY, new ControlRequestId(requestId)),
            status -> status.state() == ControlState.CANCELLED || status.state() == ControlState.FAILED);
    }

    /**
     * @param worldActions Core world actions
     * @param requestId the world action Villagers submitted
     * @return true when the action stopped now: Core's cancel (API 2.102) reports a status whenever
     *     the action goes on (committing or already ended), so an answer without one, or a failed
     *     status, means it stopped, as the quarry and plant gathering have always read it
     */
    static boolean worldAction(final WorldActionService worldActions, final UUID requestId) {
        return worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(requestId)).value()
            .map(status -> status.state() == WorldActionState.FAILED).orElse(true);
    }

    /**
     * Cancels a request whose family the caller does not track, as a field-work session's single
     * pending request may be a world action, a pickup, a transfer or an interaction: each family the
     * caller can reach is tried in turn, and the first that knows the id (Core answers
     * {@code NOT_FOUND} for an id of another family) decides.
     *
     * @param inventory Core inventory
     * @param control Core control, or null when the caller submits no interactions
     * @param worldActions Core world actions, or null when the caller submits none
     * @param requestId the request Villagers submitted
     * @return true when the request stopped now; false when Core lets it finish or knows no such id
     */
    static boolean any(
        final InventoryService inventory,
        final ControlService control,
        final WorldActionService worldActions,
        final UUID requestId
    ) {
        return family(inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, new PickupRequestId(requestId)),
                status -> status.state() == PickupState.CANCELLED || status.state() == PickupState.FAILED)
            .or(() -> family(inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, new ContainerTransferRequestId(requestId)),
                status -> status.state() == ContainerTransferState.FAILED))
            .or(() -> family(inventory.cancelCraft(VillagerOwnership.PLUGIN_KEY, new CraftRequestId(requestId)),
                status -> status.state() == CraftState.FAILED))
            .or(() -> control == null ? java.util.Optional.empty() : family(
                control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY, new ControlRequestId(requestId)),
                status -> status.state() == ControlState.CANCELLED || status.state() == ControlState.FAILED))
            .or(() -> {
                if (worldActions == null) {
                    return java.util.Optional.empty();
                }
                final ApiResult<ai.epic.core.api.world.WorldActionStatus> cancelled =
                    worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(requestId));
                return cancelled.outcome() == ApiOutcome.NOT_FOUND
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(cancelled.value().map(status -> status.state() == WorldActionState.FAILED).orElse(true));
            })
            .orElse(false);
    }

    /** Cancels and reconciles an exact original placement without releasing an unsettled request. */
    static Optional<VillagerWorkOutcomes.Outcome> terminalWorldAction(
        final WorldActionService actions, final VillagerWorkOutcomes outcomes, final ActorId actor, final UUID id
    ) {
        final var request = new WorldActionRequestId(id);
        final var cancellation = actions.cancel(VillagerOwnership.PLUGIN_KEY, request);
        if (cancellation.outcome() == ApiOutcome.NOT_FOUND && "request_not_found".equals(cancellation.code())) {
            final var receipt = actions.receipt(request);
            if (receipt.value().filter(value -> value.requestId().equals(request) && value.actorId().equals(actor)).isPresent()) {
                return Optional.of(new VillagerWorkOutcomes.Outcome(true, "committed"));
            }
            if (receipt.outcome() == ApiOutcome.NOT_FOUND) {
                return Optional.of(new VillagerWorkOutcomes.Outcome(false, "timed_out"));
            }
        }
        return outcomes.outcome(id).or(() -> cancellation.value()
            .filter(status -> status.requestId().equals(request) && status.actorId().equals(actor))
            .flatMap(status -> switch (status.state()) {
                case COMPLETED -> Optional.of(new VillagerWorkOutcomes.Outcome(true, status.detailCode()));
                case FAILED, REVIEW_REQUIRED -> Optional.of(new VillagerWorkOutcomes.Outcome(false, status.detailCode()));
                default -> Optional.empty();
            }));
    }

    /** The cancel's verdict, or empty when Core does not know the id in this family. */
    private static <T> java.util.Optional<Boolean> family(final ApiResult<T> cancelled, final java.util.function.Predicate<T> ended) {
        return cancelled.outcome() == ApiOutcome.NOT_FOUND
            ? java.util.Optional.empty()
            : java.util.Optional.of(cancelled.value().map(ended::test).orElse(false));
    }

    private static <T> boolean stopped(final ApiResult<T> cancelled, final java.util.function.Predicate<T> ended) {
        return cancelled.value().map(ended::test).orElse(false);
    }
}
