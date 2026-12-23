package ai.epic.villagers.defence;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

/**
 * Finds the player an operator or an AI tool names, and names one by ID, for what is on record against players
 * ({@link VillagerVillageDefence#players}).
 *
 * <p>A name is looked up only among the players this server has cached. Bukkit's other lookup by name can ask Mojang and
 * would hold up the server thread meanwhile. An ID needs no lookup, so it also finds a player whose name is not cached any
 * more. Server-thread only, no state of its own.</p>
 */
public final class VillagerKnownPlayers {
    private final Function<String, Optional<UUID>> cached;
    private final Function<UUID, Optional<String>> names;

    /**
     * @param cached the ID of a player this server has cached, by name
     * @param names the last known name of a player, by ID
     */
    public VillagerKnownPlayers(final Function<String, Optional<UUID>> cached, final Function<UUID, Optional<String>> names) {
        this.cached = Objects.requireNonNull(cached, "cached");
        this.names = Objects.requireNonNull(names, "names");
    }

    /** @return the players the running server knows */
    public static VillagerKnownPlayers paper() {
        return new VillagerKnownPlayers(name -> Optional.ofNullable(Bukkit.getOfflinePlayerIfCached(name)).map(OfflinePlayer::getUniqueId),
            player -> Optional.ofNullable(Bukkit.getOfflinePlayer(player).getName()));
    }

    /**
     * @param nameOrId a player's name or UUID
     * @return the player's ID, empty when it is no UUID and no cached player has that name
     */
    public Optional<UUID> find(final String nameOrId) {
        try {
            return Optional.of(UUID.fromString(nameOrId));
        } catch (final IllegalArgumentException notUuid) {
            return this.cached.apply(nameOrId);
        }
    }

    /** @param player a player's ID @return the last known name, or the ID when this server knows none */
    public String name(final UUID player) {
        return this.names.apply(player).orElseGet(player::toString);
    }
}
