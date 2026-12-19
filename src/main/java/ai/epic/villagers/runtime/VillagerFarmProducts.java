package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.VisibleEntityFact;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Item;

/**
 * Qualifies actual cake ingredients in the farmer's closed pens. Egg positions and owner
 * restrictions come from Paper. Core's current sight of the same item supplies its thrower
 * and player-death provenance, including provenance retained when drops merge.
 */
final class VillagerFarmProducts {
    static final ItemKey BUCKET = new ItemKey("minecraft:bucket");
    static final ItemKey MILK = new ItemKey("minecraft:milk_bucket");
    // Exact pinned 26.3 minecraft:eggs item tag; all native chicken variants serve cake.
    static final List<ItemKey> EGGS = List.of(new ItemKey("minecraft:egg"), new ItemKey("minecraft:blue_egg"), new ItemKey("minecraft:brown_egg"));

    record Egg(UUID id, ItemKey item, double x, double y, double z) { }

    interface EggReader {
        List<Egg> eggs(World world, VillagerAnimalPenStore.Plan pen);
        Optional<Egg> read(World world, UUID id);
    }

    private VillagerFarmProducts() { }

    static boolean availableEgg(final List<VisibleEntityFact> scene, final Egg egg) {
        return EGGS.contains(egg.item()) && scene.stream().anyMatch(fact -> fact.entityId().equals(egg.id())
            && availableDrop(fact, egg.item()));
    }

    /** Origin facts cover thrown items, player deaths and merged stacks. */
    static boolean availableDrop(final VisibleEntityFact fact, final ItemKey item) {
        return fact.entityTypeKey().equals("minecraft:item") && item.value().equals(fact.traits().get("item"))
            && VillagerGleaning.notAPlayers(fact);
    }

    static boolean milkNeeded(final Map<ItemKey,Integer> carried) {
        return carried.getOrDefault(MILK,0)<3 && carried.getOrDefault(BUCKET,0)>0;
    }

    static boolean eggNeeded(final Map<ItemKey,Integer> carried) {
        return EGGS.stream().mapToInt(item->carried.getOrDefault(item,0)).sum()<1;
    }

    static boolean inside(final VillagerAnimalPenStore.Plan pen, final World world, final double x, final double y, final double z) {
        return VillagerPenStockingTruth.inside(pen,ai.epic.villagers.core.VillagerWorldPositions.of(new Location(world,x,y,z)));
    }

    static EggReader paper() {
        return new EggReader() {
            @Override public List<Egg> eggs(final World world, final VillagerAnimalPenStore.Plan pen) {
                final var site=pen.site();
                return world.getNearbyEntities(new Location(world,site.minX()+3.5,site.feetY()+1,site.minZ()+3.5),3,2,3).stream()
                    .map(VillagerFarmProducts::egg).flatMap(Optional::stream)
                    .filter(egg->inside(pen,world,egg.x(),egg.y(),egg.z())).limit(16).toList();
            }
            @Override public Optional<Egg> read(final World world, final UUID id) {
                return egg(world.getEntity(id));
            }
        };
    }

    private static Optional<Egg> egg(final org.bukkit.entity.Entity entity) {
        if (!(entity instanceof Item item) || !item.isValid() || item.getOwner() != null) { return Optional.empty(); }
        final var key=new ItemKey(item.getItemStack().getType().getKey().toString());
        if(!EGGS.contains(key) || item.getItemStack().getAmount()<1) { return Optional.empty(); }
        final var at=item.getLocation();
        return Optional.of(new Egg(item.getUniqueId(),key,at.getX(),at.getY(),at.getZ()));
    }
}
