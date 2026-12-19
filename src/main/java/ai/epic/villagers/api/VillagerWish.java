package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Objects;

/**
 * One thing a resident wants or needs, from its wishlist (since Villagers API 2.1; the maintainer,
 * 2026-10-23: residents start with nothing and ask each other for what they lack).
 *
 * <p>A wish names the items that would fill it, preferred first: any of them counts, so a guard's
 * wish for a weapon accepts every sword and names the stone one a village can make. {@link #wanted}
 * is how many the resident wants to carry and {@link #held} how many it carries now, read from
 * Core's inventory; a wish is listed only while {@code held < wanted}. Bukkit-free and immutable,
 * so a consumer such as EpicAI-Minds may carry it to background work.</p>
 *
 * @param kind whether the resident needs it or only wants it
 * @param purpose what the item is for
 * @param accepted items that fill the wish, preferred first, at least one
 * @param wanted how many the resident wants to carry, at least 1
 * @param held how many of the accepted items it carries now, below {@code wanted}
 * @param reason a short English phrase for a prompt or a log, such as {@code "a guard needs a weapon"}
 */
public record VillagerWish(
    VillagerWishKind kind,
    VillagerWishPurpose purpose,
    List<ItemKey> accepted,
    int wanted,
    int held,
    String reason
) {
    /** Validates the components. */
    public VillagerWish {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(purpose, "purpose");
        accepted = List.copyOf(Objects.requireNonNull(accepted, "accepted"));
        Objects.requireNonNull(reason, "reason");
        if (accepted.isEmpty()) {
            throw new IllegalArgumentException("A wish accepts at least one item.");
        }
        if (wanted < 1 || held < 0 || held >= wanted) {
            throw new IllegalArgumentException("A wish wants at least one item more than it holds.");
        }
    }

    /** @return the item a supplier should give first */
    public ItemKey preferred() {
        return this.accepted.getFirst();
    }

    /** @return how many more the resident wants */
    public int missing() {
        return this.wanted - this.held;
    }
}
