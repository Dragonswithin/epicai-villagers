package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerRequestKind;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The operator's choice of which resident request kinds Villagers carries out, read once at
 * startup from {@code requests.enabled-kinds} in Villagers' {@code config.yml} (documented there)
 * and handed to {@link VillagerRequestPolicy}. A kind left out is refused {@code kind_disabled}.
 *
 * @param enabledKinds kinds Villagers accepts
 */
public record VillagerRequestSettings(Set<VillagerRequestKind> enabledKinds) {
    /**
     * The bundled default: everything but taking items from a player and fighting (the maintainer,
     * 2026-11-09, through the Minds session: fight, defend and take ship disabled until enabled).
     * Leading a player to a place (API 3.2) is a walk like go-to and ships enabled; selling from the village's store
     * (API 3.4), ordering from a crafter (API 3.5), hiring a resident (API 3.6), planting for a player (API 3.7) and placing
     * a player's blocks (API 3.9) are trades at Villagers' price, or favours, with the player's consent and ship enabled
     * too.
     */
    public static final VillagerRequestSettings DEFAULTS = new VillagerRequestSettings(EnumSet.of(
        VillagerRequestKind.FOLLOW, VillagerRequestKind.STAY, VillagerRequestKind.COME_HERE,
        VillagerRequestKind.GO_TO, VillagerRequestKind.GIVE, VillagerRequestKind.TRADE, VillagerRequestKind.LEAD,
        VillagerRequestKind.SELL_FROM_STORE, VillagerRequestKind.CRAFT_TO_ORDER, VillagerRequestKind.HIRE, VillagerRequestKind.PLANT,
        VillagerRequestKind.PLACE
    ));

    /** Copies the set. */
    public VillagerRequestSettings {
        enabledKinds = Set.copyOf(Objects.requireNonNull(enabledKinds, "enabledKinds"));
    }

    /**
     * Reads the configured kind names, ignoring case and reporting each unknown name.
     *
     * @param names configured names such as {@code follow} or {@code come_here}
     * @param unknown receives each name that is no kind
     * @return the settings for the known names
     */
    public static VillagerRequestSettings parse(final Collection<String> names, final Consumer<String> unknown) {
        final Set<VillagerRequestKind> kinds = EnumSet.noneOf(VillagerRequestKind.class);
        for (String name : names) {
            final String normalized = name == null ? "" : name.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            try {
                kinds.add(VillagerRequestKind.valueOf(normalized));
            } catch (IllegalArgumentException notAKind) {
                unknown.accept(name);
            }
        }
        return new VillagerRequestSettings(kinds);
    }
}
