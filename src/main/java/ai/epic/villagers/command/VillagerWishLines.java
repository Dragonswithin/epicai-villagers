package ai.epic.villagers.command;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The lines of {@code /epicaivillagers wishes <name>} for one resident: how many wishes it has, what it carries item by
 * item and each wish with what fills it ({@link VillagerNeedsPolicy#filledBy}), how much it holds and why it wants it.
 * The wishlist and the carried items are handed in, read by the command from the same owners the {@code resident}
 * operation of the AI tools reads; only the wording is decided here. Pure.
 */
public final class VillagerWishLines {
    private VillagerWishLines() {
    }

    /**
     * @param resident the resident
     * @param wishlist its wishlist, or why it cannot be read
     * @param carried what it carries, empty for one with no body to read
     * @return the lines to send
     */
    public static List<String> of(
        final VillagerResident resident,
        final ApiResult<List<VillagerWish>> wishlist,
        final Optional<Map<ItemKey, Integer>> carried
    ) {
        if (!wishlist.succeeded()) {
            return List.of(resident.identityName() + ": wishlist unavailable (" + wishlist.code() + ").");
        }
        final List<VillagerWish> wishes = wishlist.value().orElse(List.of());
        final List<String> lines = new ArrayList<>();
        lines.add(resident.identityName() + " (" + resident.owner().professionId() + "): " + wishes.size() + " wishes");
        lines.add("- carries: " + carried.map(counts -> new TreeMap<>(counts.entrySet().stream().collect(
            Collectors.toMap(entry -> entry.getKey().value(), Map.Entry::getValue))).toString()).orElse("not known (no body to read)"));
        for (VillagerWish wish : wishes) {
            lines.add("- " + wish.kind().name().toLowerCase(Locale.ROOT) + " " + wish.purpose().name().toLowerCase(Locale.ROOT) + " "
                + VillagerNeedsPolicy.filledBy(wish) + " " + wish.held() + "/" + wish.wanted() + ": " + wish.reason());
        }
        return List.copyOf(lines);
    }
}
