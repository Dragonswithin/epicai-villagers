package ai.epic.villagers.command;

import ai.epic.villagers.defence.VillagerHostilityLedger;
import ai.epic.villagers.defence.VillagerVillageDefence;
import java.util.Map;
import java.util.UUID;
import org.bukkit.command.CommandSender;

/**
 * The {@code hostility} part of {@code /epicaivillagers}: {@code hostility list} prints every
 * warning and hostility a village holds against a player, with the full times involved and the
 * damage the player's strikes did, and
 * {@code hostility pardon <player>} forgives a player, given by name or UUID, in every village at
 * once. The operator command checks the permission and routes here; standings live in
 * {@link VillagerVillageDefence}, which also finds and names the players. Server-thread only.
 */
final class VillagerHostilityCommand {
    private final VillagerVillageDefence defence;

    VillagerHostilityCommand(final VillagerVillageDefence defence) {
        this.defence = java.util.Objects.requireNonNull(defence, "defence");
    }

    boolean handle(final CommandSender sender, final String label, final String[] arguments) {
        if (arguments.length == 2 && "list".equalsIgnoreCase(arguments[1])) {
            final Map<VillagerHostilityLedger.Key, VillagerHostilityLedger.Standing> standings = this.defence.standings();
            sender.sendMessage("Village hostility: " + standings.size() + " on record");
            standings.forEach((key, standing) -> sender.sendMessage(
                "- player=" + this.defence.players().name(key.player()) + " village=" + key.villageKey()
                    + " warnedAt=" + standing.warnedAt()
                    + " damage=" + standing.damage()
                    + (standing.hostileUntil().isPresent()
                        ? " hostileUntil=" + standing.hostileUntil().getAsLong()
                        : " warned")
            ));
            return true;
        }
        if (arguments.length == 3 && "pardon".equalsIgnoreCase(arguments[1])) {
            final UUID player = this.defence.players().find(arguments[2]).orElse(null);
            if (player == null) {
                sender.sendMessage("No player is known by `" + arguments[2] + "`.");
                return true;
            }
            sender.sendMessage(this.defence.pardon(player)
                ? "Pardoned " + arguments[2] + " in every village."
                : arguments[2] + " had no warning or hostility to pardon.");
            return true;
        }
        sender.sendMessage("Usage: /" + label + " hostility <list|pardon <player>>");
        return true;
    }
}
