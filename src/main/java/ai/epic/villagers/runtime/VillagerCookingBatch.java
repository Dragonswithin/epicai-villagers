package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerSlotRole;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.FurnaceBatch;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.role.VillagerSmeltingRecipes;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable furnace order for one worker, original native body, station and intended destination.
 * Food, iron or copper stock, and charcoal left without its receiver each bind the original chest. Directed work keeps
 * the worker's own output or binds a distinct recipient.
 * Coordinates and movement keys survive a restart. Core owns the physical inventories, furnace
 * production and actual transfer quantities. A cooked item matching the recipe is never proof
 * that the furnace produced it for this order. A fuel, output or storage step Core refused before anything moved is
 * asked again under a further key ({@link #attempt}), since Core answers a repeated key with its first receipt.
 */
record VillagerCookingBatch(UUID id, ActorId actor, UUID character, UUID body, String village, UUID world,
        String worldKey, BlockCoordinate furnace, Optional<BlockCoordinate> chest, ItemKey raw, ItemKey cooked, int requested,
        Destination destination, ai.epic.villagers.api.VillagerWishPurpose purpose, Optional<Recipient> recipient) {
    /** A self-directed workpiece is fulfilled by the physical receipt into the original cook's own inventory. */
    enum Destination { FOOD_STOCK, MATERIAL_STOCK, SELF, NEIGHBOUR }

    /**
     * What a furnace order may make for the village's chests besides food: the two stocked metals, and the charcoal
     * {@link VillagerSmelting} finishes for the chests once the neighbour it was ordered for no longer wishes for it.
     */
    private static final java.util.Set<String> STOCKED_MATERIALS =
        java.util.Set.of("minecraft:iron_ingot", "minecraft:copper_ingot", "minecraft:charcoal");

    /** Original resident incarnation and native body for a directed handover. */
    record Recipient(ActorId actor, UUID character, UUID body) {
        Recipient { Objects.requireNonNull(actor); Objects.requireNonNull(character); Objects.requireNonNull(body); }
        static Optional<Recipient> of(VillagerResidentView view) {
            return view.snapshot().bindingAvailable() && VillagerOwnership.owns(view.snapshot().ownerKey())
                ? VillagerResidentDirectory.providerEntityId(view.snapshot()).map(id -> new Recipient(view.actorId(),view.resident().identityId(),id))
                : Optional.empty();
        }
        boolean matches(VillagerResidentView view) { return of(view).filter(this::equals).isPresent(); }
    }

    VillagerCookingBatch(UUID id, ActorId actor, UUID character, UUID body, String village, UUID world, String worldKey,
                         BlockCoordinate furnace, Optional<BlockCoordinate> chest, ItemKey raw, ItemKey cooked, int requested,
                         Destination destination, ai.epic.villagers.api.VillagerWishPurpose purpose) {
        this(id,actor,character,body,village,world,worldKey,furnace,chest,raw,cooked,requested,destination,purpose,Optional.empty());
    }

    VillagerCookingBatch(UUID id, ActorId actor, UUID character, UUID body, String village, UUID world, String worldKey,
                         BlockCoordinate furnace, BlockCoordinate storage, ItemKey raw, ItemKey cooked, int requested) {
        this(id,actor,character,body,village,world,worldKey,furnace,Optional.of(storage),raw,cooked,requested,
            Destination.FOOD_STOCK,ai.epic.villagers.api.VillagerWishPurpose.FOOD);
    }

    BlockCoordinate storage() { return chest.orElseThrow(); }

    boolean cooking() { return destination == Destination.FOOD_STOCK; }
    boolean shelves() { return chest.isPresent(); }
    String table() { return cooking() ? "cooking_batches" : "directed_smelts"; }

    VillagerCookingBatch {
        Objects.requireNonNull(id);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(character);
        Objects.requireNonNull(body);
        Objects.requireNonNull(village);
        Objects.requireNonNull(world);
        Objects.requireNonNull(worldKey);
        Objects.requireNonNull(furnace);
        Objects.requireNonNull(chest);
        Objects.requireNonNull(destination);
        Objects.requireNonNull(purpose);
        Objects.requireNonNull(recipient);
        Objects.requireNonNull(raw);
        Objects.requireNonNull(cooked);
        if (village.isBlank() || worldKey.isBlank() || chest.filter(furnace::equals).isPresent()
                || chest.isPresent() != (destination == Destination.FOOD_STOCK || destination == Destination.MATERIAL_STOCK)
                || recipient.isPresent() != (destination == Destination.NEIGHBOUR)
                || recipient.filter(p -> p.actor().equals(actor) || p.character().equals(character) || p.body().equals(body)).isPresent()
                || (destination == Destination.FOOD_STOCK) != (purpose == ai.epic.villagers.api.VillagerWishPurpose.FOOD)
                || destination == Destination.MATERIAL_STOCK && !STOCKED_MATERIALS.contains(cooked.value())
                || requested < 1 || requested > (destination == Destination.FOOD_STOCK ? VillagerSmelting.COOK_AT_ONCE : VillagerSmelting.MAXIMUM_AMOUNT)
                || VillagerSmeltingRecipes.cookedFoods().contains(cooked) != (destination == Destination.FOOD_STOCK)
                || VillagerSmeltingRecipes.recipe(cooked).filter(recipe -> recipe.input().contains(raw)).isEmpty()) {
            throw new IllegalArgumentException("Invalid resident cooking order.");
        }
    }

    /** The current capture may be another body or another character at the same bed. */
    boolean matches(VillagerResidentView resident) {
        return actor.equals(resident.actorId()) && character.equals(resident.resident().identityId())
            && village.equals(resident.villageKey()) && world.equals(resident.world().getUID())
            && resident.snapshot().bindingAvailable() && VillagerOwnership.owns(resident.snapshot().ownerKey())
            && VillagerResidentDirectory.providerEntityId(resident.snapshot()).filter(body::equals).isPresent()
            && resident.snapshot().position().filter(at -> world.equals(at.worldId()) && worldKey.equals(at.worldKey())).isPresent();
    }

    SubmissionKey key(String step) {
        return new SubmissionKey("cook/" + id + "/" + step);
    }

    /** What follows a step's first key in the key of a further attempt, before the count of refusals. */
    private static final String AGAIN = "/again/";

    /**
     * The same step under the key of a further attempt. Core keeps every key for good and answers a repeated one with
     * its first receipt, so a step it refused before anything moved can be asked again only under another key; the
     * refused attempts stay in the journal under theirs.
     *
     * @param step the step as {@link #fuel}, {@link #output} or {@link #store} built it
     * @param refused how many attempts of the step Core has refused; 0 gives the step itself
     * @return the step with the key of that attempt
     */
    static ExactContainerTransfer.Request attempt(ExactContainerTransfer.Request step, int refused) {
        if (refused < 0) { throw new IllegalArgumentException("A step has no attempt before its first."); }
        return refused == 0 ? step : new ExactContainerTransfer.Request(step.owner(), new SubmissionKey(step.key().value() + AGAIN + refused),
            step.actor(), step.container(), step.direction(), step.item(), step.amount(), step.componentSha256(), step.slot(),
            step.furnaceBatch(), step.placedStorage());
    }

    /** @return the key of a step's first attempt, whichever attempt of it the given key names */
    static SubmissionKey firstKey(SubmissionKey key) {
        final int at = key.value().indexOf(AGAIN);
        return at < 0 ? key : new SubmissionKey(key.value().substring(0, at));
    }

    WorldPosition position(BlockCoordinate cell) {
        return new WorldPosition(world, worldKey, cell.x() + 0.5, cell.y(), cell.z() + 0.5, 0, 0);
    }

    FurnaceBatch.Link link(Optional<UUID> inputOperation) {
        return new FurnaceBatch.Link(key("input"), inputOperation.map(ContainerTransferRequestId::new), raw, cooked, VillagerSmeltingRecipes.nativeRecipeKey(raw,cooked));
    }

    ExactContainerTransfer.Request input() {
        return new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY, key("input"), actor, position(furnace),
            ContainerTransferDirection.DEPOSIT, raw, requested, Optional.empty(), Optional.of(ContainerSlotRole.INPUT), Optional.of(link(Optional.empty())));
    }

    ExactContainerTransfer.Request fuel(UUID originalInput, int consumed, ItemKey item, int amount) {
        if (!VillagerSmeltingRecipes.fuels().contains(item) || consumed < 0 || consumed >= requested || amount < 1 || amount > VillagerSmeltingRecipes.needed(item, requested)) {
            throw new IllegalArgumentException("Fuel must come from the original cooking bill.");
        }
        return new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY, key("fuel/" + consumed), actor, position(furnace),
            ContainerTransferDirection.DEPOSIT, item, amount, Optional.empty(), Optional.of(ContainerSlotRole.FUEL), Optional.of(link(Optional.of(originalInput))));
    }

    ExactContainerTransfer.Request output(UUID originalInput, int collected, int available) {
        if (collected < 0 || available <= 0 || available > requested - collected) {
            throw new IllegalArgumentException("Collection exceeds original food.");
        }
        return new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY,key("output/" + collected),actor,position(furnace),
            ContainerTransferDirection.WITHDRAW,cooked,available,Optional.empty(),Optional.of(ContainerSlotRole.OUTPUT),
            Optional.of(link(Optional.of(originalInput))));
    }

    /** Stores only a real, component-qualified parcel from this batch's original native output claim. */
    ExactContainerTransfer.Request store(UUID claim, int source, String component, int confirmed, int alreadyStored) {
        Objects.requireNonNull(claim);
        if (source < 0 || source >= requested || confirmed > requested || alreadyStored < 0 || confirmed <= alreadyStored) {
            throw new IllegalArgumentException("Storage requires an unshelved quantity of confirmed cooked output.");
        }
        return new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY,
            key("store/" + claim + "/" + source + "/" + alreadyStored), actor, position(storage()),
            ContainerTransferDirection.DEPOSIT, cooked, confirmed - alreadyStored, Optional.of(component), Optional.empty());
    }
}
