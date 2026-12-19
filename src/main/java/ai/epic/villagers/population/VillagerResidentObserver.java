package ai.epic.villagers.population;

/**
 * Receives resident identity transitions from the owners that make them: the
 * {@link VillagerResidentRoster} for recorded, replaced, and removed rows and the
 * {@link VillagerReplacementCoordinator} for deaths. The public event service in
 * {@code ai.epic.villagers.service} implements this to publish
 * {@code ai.epic.villagers.api.VillagerResidentEvent}s; the population package itself keeps no
 * listeners. Callbacks run on the server thread inside the mutation and must not mutate the
 * roster or debts re-entrantly.
 */
public interface VillagerResidentObserver {
    /** Observer that ignores every transition. */
    VillagerResidentObserver NONE = new VillagerResidentObserver() {
        @Override
        public void residentRecorded(final VillagerResident resident) {
        }

        @Override
        public void residentDied(final VillagerResident resident, final String cause) {
        }

        @Override
        public void residentReplaced(
            final VillagerResident previous,
            final VillagerResident replacement
        ) {
        }

        @Override
        public void residentRemoved(final VillagerResident resident) {
        }
    };

    /**
     * A character was recorded for a bed slot that had none.
     *
     * @param resident the new roster row
     */
    void residentRecorded(VillagerResident resident);

    /**
     * A resident's body died and a replacement debt was queued; the row stays until the
     * replacement is live.
     *
     * @param resident the deceased roster row
     * @param cause Core's damage type path, such as {@code mob_attack}
     */
    void residentDied(VillagerResident resident, String cause);

    /**
     * A different character identity took over an occupied bed slot.
     *
     * @param previous the retired roster row
     * @param replacement the new roster row
     */
    void residentReplaced(VillagerResident previous, VillagerResident replacement);

    /**
     * A roster row was removed without a successor.
     *
     * @param resident the removed roster row
     */
    void residentRemoved(VillagerResident resident);
}
