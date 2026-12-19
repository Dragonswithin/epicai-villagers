package ai.epic.villagers.api;

import java.util.Objects;

/**
 * One price a resident would be hired at (since Villagers API 3.6), from {@link VillagerHireOffer}: "{@code minutes} of
 * this work for {@code currencyAmount} of the currency", the smallest whole pair that meets its wage, rounded in its
 * favour, as {@link VillagerPriceTerms} are.
 *
 * @param work the work
 * @param minutes how many minutes, at least 1
 * @param currencyAmount for how many of the currency, at least 1
 */
public record VillagerHireTerms(VillagerHireWork work, int minutes, int currencyAmount) {
    /** Validates the components. */
    public VillagerHireTerms {
        Objects.requireNonNull(work, "work");
        if (minutes < 1 || currencyAmount < 1) {
            throw new IllegalArgumentException("Hire terms name at least one minute and one currency.");
        }
    }
}
