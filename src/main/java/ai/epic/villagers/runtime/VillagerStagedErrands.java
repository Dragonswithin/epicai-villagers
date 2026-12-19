package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import java.util.List;
import java.util.Optional;

/**
 * The stages of a request done in steps, for {@link VillagerRequestRunner}'s one staged loop: a craft order
 * ({@link VillagerCraftErrands}), a planting ({@link VillagerPlantErrands}) and a placing ({@link VillagerPlaceErrands}).
 * The owner says what comes next ({@link #advance}); the runner makes the exchanges with the player it asks for and says
 * when one completed ({@link #exchanged}), and at an end forgets the request ({@link #forget}). Each owner tells the ledger
 * ({@link VillagerObligations}) what its uses discharge, in the step Core reports them; what is owed back after an end
 * is the ledger's alone. Server-thread only.
 */
interface VillagerStagedErrands {
    /**
     * What the runner does next for a staged request.
     *
     * @param code the progress code while working, the last step's end code when done, or the failure's code
     * @param failed whether it failed
     * @param exchange the exchange to make now, when the stage is one: what the resident gives and what the player gives
     * @param last whether that exchange, or this step with no exchange, is the last: the request is done when it completes
     */
    record Next(String code, boolean failed, Optional<List<List<ExchangeLine>>> exchange, boolean last) {
        static Next working(final String code) {
            return new Next(code, false, Optional.empty(), false);
        }

        static Next failure(final String code) {
            return new Next(code, true, Optional.empty(), false);
        }

        static Next done(final String code) {
            return new Next(code, false, Optional.empty(), true);
        }

        static Next exchange(final List<ExchangeLine> residentGives, final List<ExchangeLine> playerGives, final boolean last, final String code) {
            return new Next(code, false, Optional.of(List.of(residentGives, playerGives)), last);
        }
    }

    /**
     * Advances a staged request.
     *
     * @param requestId the request
     * @param resident the resident, as captured now
     * @param capture the residents now
     * @param action the request's action, of the kind this owner serves
     * @param currentTick server tick
     * @return what the runner does next
     */
    Next advance(VillagerRequestId requestId, VillagerResidentView resident, VillagerResidentCapture capture, VillagerRequestAction action,
        long currentTick);

    /** @param requestId a request whose exchange, not its last step, completed */
    void exchanged(VillagerRequestId requestId);

    /**
     * Ends a request, done or not: cancels the owner's Core work and forgets it. What the resident owes back of it is the
     * ledger's ({@link VillagerObligations}), written as the goods came and as they were used, never worked out here.
     *
     * @param requestId the request
     * @param resident the resident's actor
     */
    void forget(VillagerRequestId requestId, ActorId resident);
}
