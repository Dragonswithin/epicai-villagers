package ai.epic.villagers.api;

/** Where a deal between two residents stands (since Villagers API 2.13). */
public enum VillagerDealOutcome {
    /**
     * The two agreed and Core is moving the goods; not final. It becomes {@link #STRUCK} or
     * {@link #FAILED}, usually within a second or two. A consumer should not remember or voice the
     * deal as done yet.
     */
    AGREED,
    /** The goods changed hands. Final. */
    STRUCK,
    /** They could not agree; nothing moved. Final. */
    NO_DEAL,
    /** They agreed, but the exchange did not complete; nothing moved. Final. */
    FAILED;

    /** @return true for every outcome but {@link #AGREED} */
    public boolean isFinal() {
        return this != AGREED;
    }
}
