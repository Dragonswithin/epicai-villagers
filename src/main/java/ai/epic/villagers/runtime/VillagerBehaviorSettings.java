package ai.epic.villagers.runtime;

import ai.epic.core.api.capability.MobTargeting;
import ai.epic.villagers.behavior.VillagerConductPolicy;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The operator's behavior choices from Villagers' {@code config.yml}, read once at startup by
 * the plugin and handed to {@link VillagerRuntimeHost}; each key is documented in the bundled
 * {@code config.yml}.
 *
 * @param greetingTicks {@code greetings.hold-ticks}: how long a resident a player right-clicks
 *     faces them, 0 to {@link VillagerPlayerGreetings#MAX_HOLD_TICKS} ticks, 0 for never
 * @param livestockWork {@code livestock.enabled}: whether crop farmers build physical pens and
 *     shepherds, ranchers, and swineherds shear and breed their herds and weavers shear sheep
 *     ({@link VillagerHerdWorkCoordinator})
 * @param mobTargeting {@code residents.mob-targeting}: how hostile mobs treat residents,
 *     {@link MobTargeting#AS_PLAYER} ({@code player}) or {@link MobTargeting#AS_VILLAGER}
 *     ({@code villager}), applied by {@link VillagerResidentReconciler}
 */
public record VillagerBehaviorSettings(int greetingTicks, boolean livestockWork, MobTargeting mobTargeting) {
    /** The bundled defaults: five-second greetings, no livestock work, mobs hunting residents as players. */
    public static final VillagerBehaviorSettings DEFAULTS = new VillagerBehaviorSettings(
        VillagerPlayerGreetings.DEFAULT_HOLD_TICKS, false, VillagerConductPolicy.DEFAULT_MOB_TARGETING
    );

    /** Validates the greeting length and the targeting mode. */
    public VillagerBehaviorSettings {
        Objects.requireNonNull(mobTargeting, "mobTargeting");
        if (mobTargeting != MobTargeting.AS_PLAYER && mobTargeting != MobTargeting.AS_VILLAGER) {
            throw new IllegalArgumentException("residents.mob-targeting must be player or villager.");
        }
        if (greetingTicks < 0 || greetingTicks > VillagerPlayerGreetings.MAX_HOLD_TICKS) {
            throw new IllegalArgumentException(
                "greetings.hold-ticks must be 0 to " + VillagerPlayerGreetings.MAX_HOLD_TICKS + "."
            );
        }
    }

    /**
     * Reads a {@code residents.mob-targeting} value.
     *
     * @param value the configured word
     * @return the mode for {@code player} or {@code villager}, ignoring case, otherwise empty
     */
    public static Optional<MobTargeting> mobTargeting(final String value) {
        return switch (value == null ? "" : value.trim().toLowerCase(Locale.ROOT)) {
            case "player" -> Optional.of(MobTargeting.AS_PLAYER);
            case "villager" -> Optional.of(MobTargeting.AS_VILLAGER);
            default -> Optional.empty();
        };
    }
}
