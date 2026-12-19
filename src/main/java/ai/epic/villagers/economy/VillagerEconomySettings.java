package ai.epic.villagers.economy;

import java.util.Objects;

/**
 * The operator's village-economy choices from Villagers' {@code config.yml}, read once at startup
 * by the plugin and handed to the runtime; each key is documented in the bundled {@code config.yml}.
 *
 * @param blocksPerDay {@code mining.blocks-per-day}: how many blocks each miner digs in a Minecraft
 *     day, ores included, 1 to {@link #MAXIMUM_BLOCKS_PER_DAY} ("60 a day"; 20 since
 *     2026-10-23 until then)
 * @param caps {@code storage.caps} and {@code storage.default-cap}: how much of each kind of item a
 *     village keeps in its chests before its producers pause
 */
public record VillagerEconomySettings(int blocksPerDay, VillagerStorageCaps caps) {
    /** The most blocks a day a miner may be set to dig. */
    public static final int MAXIMUM_BLOCKS_PER_DAY = 1_000;
    /** The bundled defaults: 60 blocks a day, the large caps. */
    public static final VillagerEconomySettings DEFAULTS = new VillagerEconomySettings(60, VillagerStorageCaps.DEFAULTS);

    /** Validates the digging rate. */
    public VillagerEconomySettings {
        Objects.requireNonNull(caps, "caps");
        if (blocksPerDay < 1 || blocksPerDay > MAXIMUM_BLOCKS_PER_DAY) {
            throw new IllegalArgumentException("mining.blocks-per-day must be 1 to " + MAXIMUM_BLOCKS_PER_DAY + ".");
        }
    }
}
