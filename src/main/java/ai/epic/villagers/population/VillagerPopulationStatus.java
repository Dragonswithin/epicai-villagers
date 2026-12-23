package ai.epic.villagers.population;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * How many residents Villagers keeps, which dead ones still wait for a replacement, whether residents are parked and who
 * is still missing since an unpark: the one read behind {@code /epicaivillagers status}
 * ({@code ai.epic.villagers.command.VillagerStatusLines}) and the {@code status}, {@code villages}, {@code residents},
 * {@code resident} and {@code replacements} operations of the AI tools.
 *
 * <p>{@link #read} takes it from the roster, the replacement coordinator and the parking owner on the server thread and
 * changes nothing. The value itself is immutable and safe to carry elsewhere.</p>
 *
 * @param residents residents in the roster, which keeps a dead resident's row until its replacement lives
 * @param pending the replacements still owed, ordered by bed slot
 * @param parking whether residents live in Core
 * @param restoring residents whose restore Core is still running
 * @param missing residents an unpark could not bring back yet, each with its bed kept
 */
public record VillagerPopulationStatus(
    int residents,
    List<Pending> pending,
    VillagerResidentParking.State parking,
    int restoring,
    List<VillagerMissingResident> missing
) {
    /** Copies the pending replacements and the missing residents. */
    public VillagerPopulationStatus {
        pending = List.copyOf(Objects.requireNonNull(pending, "pending"));
        Objects.requireNonNull(parking, "parking");
        missing = List.copyOf(Objects.requireNonNull(missing, "missing"));
    }

    /**
     * One replacement still owed.
     *
     * @param debt the recorded replacement
     * @param lastRefusal why the last attempt this runtime was refused, as {@code code:message}; it may have cleared
     *     since, and is empty when no attempt reached a check
     */
    public record Pending(VillagerReplacementDebt debt, Optional<String> lastRefusal) {
        /** Validates the parts. */
        public Pending {
            Objects.requireNonNull(debt, "debt");
            Objects.requireNonNull(lastRefusal, "lastRefusal");
        }
    }

    /**
     * Reads the present population state.
     *
     * @param roster the resident roster
     * @param replacements the owner of pending replacements
     * @param parking the owner of parked residents
     * @return the state now
     */
    public static VillagerPopulationStatus read(
        final VillagerResidentRoster roster,
        final VillagerReplacementCoordinator replacements,
        final VillagerResidentParking parking
    ) {
        return new VillagerPopulationStatus(
            roster.size(),
            replacements.pendingDebts().stream()
                .map(debt -> new Pending(debt, replacements.lastAdmissionRefusal(debt.bedSlotKey())))
                .toList(),
            parking.state(),
            parking.restoringCount(),
            parking.missing()
        );
    }
}
