package ai.epic.villagers.tools;

import ai.epic.villagers.defence.VillagerHostilityLedger;
import ai.epic.villagers.defence.VillagerVillageDefence;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.UUID;

/**
 * Plans and makes the change {@code pardon_player}, which nothing can undo: every village forgives a player, as
 * {@code /epicaivillagers hostility pardon <player>} does it, through the same {@link VillagerVillageDefence#pardon}.
 *
 * <p>The state before is each warning and hostility in force ({@link VillagerVillageDefence#held}); its times are fixed until
 * the next offence, which refuses the plan. A player nobody holds anything against is refused, also while the ledger still
 * lists something that has run out. The pardon only logs a save that failed, and the next server start would bring the
 * hostility back; so the file is read again, and a player it still names breaks the change off. Server thread only.</p>
 */
final class PardonPlayerChange {
    private final VillageToolOwners owners;

    /** @param owners the owners of the villages' defence, of their names and of the worlds */
    PardonPlayerChange(final VillageToolOwners owners) {
        this.owners = owners;
    }

    /**
     * Looks at what stands against a player, without touching it.
     *
     * @param input holds {@code player}, a name or a UUID
     * @return the permanent change with every warning and hostility it deletes
     * @throws ToolFailure when no player is known by that name, or no village holds anything against them
     */
    ToolCatalog.Change plan(final ToolCatalog.Input input) throws ToolFailure {
        final VillagerVillageDefence defence = this.owners.defence();
        final UUID player = defence.players().find(input.text("player")).orElseThrow(() -> new ToolFailure(ToolFailure.Code.NOT_FOUND,
            "No player is known by that name. Give it as this server last saw it, or give the player's UUID."));
        final SortedMap<String, VillagerHostilityLedger.Standing> held = defence.held(player, this.owners.worlds());
        final String name = defence.players().name(player);
        if (held.isEmpty()) {
            throw new ToolFailure(ToolFailure.Code.REFUSED, name + " has no warning or hostility to pardon, so nothing would change.");
        }
        return ToolCatalog.Change.permanent(this.effect(name, held), this.shown(player, name, held), () -> {
            defence.pardon(player);
            final SortedMap<String, VillagerHostilityLedger.Standing> left = defence.held(player, this.owners.worlds());
            if (!left.isEmpty() || defence.saved(player)) {
                throw new IllegalStateException(left.isEmpty()
                    ? "The player is pardoned until the next start, but the saved file still holds the hostility"
                    : "A village still holds something against the player");
            }
            return this.shown(player, name, left);
        });
    }

    private Map<String, Object> shown(final UUID player, final String name, final SortedMap<String, VillagerHostilityLedger.Standing> held) {
        return ToolJson.object("playerId", player.toString(), "player", name, "villages", held.entrySet().stream().map(entry -> {
            final VillagerHostilityLedger.Standing standing = entry.getValue();
            return ToolJson.object("villageId", entry.getKey(), "villageName", this.owners.villageNames().apply(entry.getKey()).orElse(null),
                "state", standing.hostileUntil().isPresent() ? "hostile" : "warned", "warnedAtTick", standing.warnedAt(),
                "damageInHalfHearts", standing.damage(), "hostileUntilTick", Answers.orNull(standing.hostileUntil()));
        }).toList());
    }

    private String effect(final String name, final SortedMap<String, VillagerHostilityLedger.Standing> held) {
        final List<String> hostile = new ArrayList<>();
        final List<String> warned = new ArrayList<>();
        held.forEach((village, standing) -> (standing.hostileUntil().isPresent() ? hostile : warned)
            .add(Answers.village(village, this.owners.villageNames())));
        final List<String> says = new ArrayList<>();
        if (!hostile.isEmpty()) {
            says.add(name + " is no longer held hostile by " + Answers.listed(hostile) + ", so guards there leave them alone.");
        }
        if (!warned.isEmpty()) {
            says.add("The warning" + (warned.size() == 1 ? "" : "s") + " against " + (hostile.isEmpty() ? name : "them") + " by "
                + Answers.listed(warned) + (warned.size() == 1 ? " is" : " are") + " dropped.");
        }
        says.add("A next offence there earns only a warning again, unless it kills a resident. The record is deleted for good.");
        return String.join(" ", says);
    }
}
