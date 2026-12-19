package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Objects;
import java.util.Optional;

/**
 * One line of a priced exchange as the resident values it (since Villagers API 2.11).
 *
 * @param item the item
 * @param amount how many, at least 1
 * @param worth what the line is worth to the resident, in EpicAI-Core's economy unit, at least 0; for reasoning,
 *     not for display
 * @param basis how the worth was reached
 * @param refusal on a line the resident would give, why it cannot ({@code item_not_carried},
 *     {@code item_needed}); empty when it can, and always empty on a line the resident receives
 */
public record VillagerQuoteLine(ItemKey item, int amount, double worth, VillagerQuoteBasis basis, Optional<String> refusal) {
    /** Validates the components. */
    public VillagerQuoteLine {
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(basis, "basis");
        refusal = refusal == null ? Optional.empty() : refusal;
        if (amount < 1) {
            throw new IllegalArgumentException("A quote line has at least one item.");
        }
        if (!(worth >= 0.0D) || !Double.isFinite(worth)) {
            throw new IllegalArgumentException("A quote line's worth is finite and not negative.");
        }
    }
}
