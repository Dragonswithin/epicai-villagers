package ai.epic.villagers.command;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.inventory.Loadout;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Stocks one resident with a guard's raid kit for a live test: the operator's
 * {@code /epicaivillagers kit <actor id prefix>}.
 *
 * <p>Residents start with nothing and earn gear through wishes and crafting (commit
 * {@code 1f342d9}), so a raid that tests Core's guard fighting needs its guards staged first, as
 * the console stages Bad Omen. The kit is the former standard guard loadout: exact equipment (iron
 * sword in the main hand, shield in the off hand, full iron armour), which replaces what the body
 * wears, and minimum carried supplies (crossbow, 64 arrows, 16 bread, 4 golden apples, a splash
 * potion of strong healing), which only top up. Villagers submits it as the resident's owner through
 * {@link MannequinService#ensureLoadout(ai.epic.core.api.actor.PluginKey, ActorId, Loadout)}; Core
 * applies it atomically and persists it. Nothing restocks it afterwards.
 *
 * <p>{@code /epicaivillagers unkit <actor id prefix> <x> <y> <z>} takes a staged kit back, so a
 * village's guards start with only what their village makes: an empty exact
 * equipment ({@code ensureLoadout}, which deletes what the body wears) and, since nothing deletes a
 * carried item, a deposit of the first kit supply still carried into the chest at those coordinates
 * in the resident's world ({@code inventory().submitContainerTransfer}, Core walking the resident
 * to it), which the operator empties by console; run it again for each supply.</p>
 *
 * <p>{@code /epicaivillagers supply <actor id prefix> <item_key> <amount>} stages one fixture supply for a live test
 * (in the question dialog: "Stage it on the test server", which named giving a crafter 3 leather and 1 iron
 * ingot for a saddle): it adds that many of the item to what the resident carries through the same
 * {@code ensureLoadout}, passing back unchanged the exact equipment Core's own inventory snapshot reports, so nothing
 * worn is replaced or removed. It refuses when the snapshot is unreadable or incomplete. Server-thread only.</p>
 */
final class VillagerRaidKit {
    static final Loadout KIT = new Loadout(
        Map.of(
            EquipmentSlot.MAIN_HAND, one("minecraft:iron_sword"),
            EquipmentSlot.OFF_HAND, one("minecraft:shield"),
            EquipmentSlot.HEAD, one("minecraft:iron_helmet"),
            EquipmentSlot.CHEST, one("minecraft:iron_chestplate"),
            EquipmentSlot.LEGS, one("minecraft:iron_leggings"),
            EquipmentSlot.FEET, one("minecraft:iron_boots")
        ),
        List.of(
            one("minecraft:crossbow"),
            stack("minecraft:arrow", 64),
            stack("minecraft:bread", 16),
            stack("minecraft:golden_apple", 4),
            new ItemStackSnapshot(
                new ItemKey("minecraft:splash_potion"), 1, 1, OptionalInt.empty(), OptionalInt.empty(), false,
                Map.of(), true, Optional.of("minecraft:strong_healing"), Optional.empty(), Map.of()
            )
        )
    );

    private final MannequinService mannequins;
    private final InventoryService inventory;
    private final VillagerResidentRoster roster;

    VillagerRaidKit(final MannequinService mannequins, final InventoryService inventory, final VillagerResidentRoster roster) {
        this.mannequins = Objects.requireNonNull(mannequins, "mannequins");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.roster = Objects.requireNonNull(roster, "roster");
    }

    /**
     * Takes a staged kit back from the first roster resident whose actor id starts with a prefix.
     *
     * @param actorPrefix the start of the resident's actor id
     * @param x the chest's block x
     * @param y the chest's block y
     * @param z the chest's block z
     * @return the line to show the operator
     */
    String unstock(final String actorPrefix, final int x, final int y, final int z) {
        final Optional<VillagerResident> resident = this.resident(actorPrefix);
        if (resident.isEmpty()) {
            return "No resident's actor id starts with " + actorPrefix + ".";
        }
        final ActorId actorId = resident.orElseThrow().actorId();
        final String name = resident.orElseThrow().identityName();
        final ApiResult<ActorId> bare = this.mannequins.ensureLoadout(VillagerOwnership.PLUGIN_KEY, actorId, Loadout.empty());
        if (!bare.succeeded()) {
            return name + "'s equipment was not cleared: " + bare.code() + ".";
        }
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(actorId).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        final Optional<ItemKey> supply = KIT.minimumInventory().stream().map(ItemStackSnapshot::key)
            .filter(item -> !"minecraft:bread".equals(item.value()) && carried.getOrDefault(item, 0) > 0)
            .findFirst();
        if (supply.isEmpty()) {
            return name + " wears nothing and carries no kit supply.";
        }
        final org.bukkit.World world = org.bukkit.Bukkit.getWorld(resident.orElseThrow().owner().worldUuid());
        if (world == null) {
            return name + "'s world is not loaded.";
        }
        final ApiResult<?> deposit = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, ai.epic.villagers.core.VillagerWorldPositions.blockCenter(world, x, y, z),
            ContainerTransferDirection.DEPOSIT, supply.orElseThrow(), carried.get(supply.orElseThrow()),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        return name + " wears nothing; deposit of " + supply.orElseThrow().value() + " "
            + (deposit.value().isPresent() ? "submitted" : "refused: " + deposit.code()) + ".";
    }

    private Optional<VillagerResident> resident(final String actorPrefix) {
        return this.roster.all().stream()
            .filter(candidate -> candidate.actorId().toString().startsWith(actorPrefix))
            .findFirst();
    }

    /**
     * Stocks the first roster resident whose actor id starts with a prefix.
     *
     * @param actorPrefix the start of the resident's actor id
     * @return the line to show the operator
     */
    String stock(final String actorPrefix) {
        final Optional<VillagerResident> resident = this.resident(actorPrefix);
        if (resident.isEmpty()) {
            return "No resident's actor id starts with " + actorPrefix + ".";
        }
        final ApiResult<ActorId> result = this.mannequins.ensureLoadout(
            VillagerOwnership.PLUGIN_KEY, resident.orElseThrow().actorId(), KIT
        );
        return result.succeeded()
            ? resident.orElseThrow().identityName() + " carries the raid kit."
            : resident.orElseThrow().identityName() + "'s kit was refused: " + result.code() + ".";
    }

    /**
     * Adds a fixture supply to what the first roster resident whose actor id starts with a prefix carries.
     *
     * @param actorPrefix the start of the resident's actor id
     * @param item the item's namespaced key
     * @param amount how many more it should carry, 1 to 64
     * @return the line to show the operator
     */
    String supply(final String actorPrefix, final String item, final int amount) {
        final Optional<VillagerResident> resident = this.resident(actorPrefix);
        if (resident.isEmpty()) {
            return "No resident's actor id starts with " + actorPrefix + ".";
        }
        if (amount < 1 || amount > 64 || org.bukkit.Material.matchMaterial(item) == null) {
            return "Supply refused: give a known item key and an amount of 1 to 64.";
        }
        final ActorId actorId = resident.orElseThrow().actorId();
        final String name = resident.orElseThrow().identityName();
        final Optional<InventorySnapshot> read = this.inventory.snapshot(actorId).value().filter(InventorySnapshot::detailsComplete);
        if (read.isEmpty()) {
            return "Supply refused: " + name + "'s inventory cannot be read completely now.";
        }
        final ItemKey key = new ItemKey(item);
        final int carried = read.orElseThrow().aggregateCounts().getOrDefault(key, 0);
        final ApiResult<ActorId> result = this.mannequins.ensureLoadout(VillagerOwnership.PLUGIN_KEY, actorId,
            new Loadout(read.orElseThrow().equipment(), List.of(stack(item, carried + amount))));
        return result.succeeded()
            ? "Fixture supply staged: " + name + " now carries at least " + (carried + amount) + " " + item
                + "; what it wears is unchanged. This is a test fixture, not something the village made or gathered."
            : name + "'s supply was refused: " + result.code() + ".";
    }

    private static ItemStackSnapshot one(final String key) {
        return stack(key, 1);
    }

    private static ItemStackSnapshot stack(final String key, final int amount) {
        return new ItemStackSnapshot(
            new ItemKey(key), amount, Math.max(amount, 64), OptionalInt.empty(), OptionalInt.empty(), false,
            Map.of(), true, Optional.empty(), Optional.empty(), Map.of()
        );
    }
}
