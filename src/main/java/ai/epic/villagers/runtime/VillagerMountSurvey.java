package ai.epic.villagers.runtime;

import ai.epic.core.api.control.HorseTamingSnapshot;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.AbstractHorse;

/** Loaded local candidates only; Core's native snapshot remains authoritative for taming/ownership. */
final class VillagerMountSurvey {
    private static final Set<String> TAMING_TYPES=Set.of("minecraft:horse","minecraft:donkey","minecraft:mule","minecraft:llama");
    interface Reader { List<UUID> candidates(VillagerResidentView view); }
    private VillagerMountSurvey() { }

    static boolean unownedAdult(final VillagerResidentView view,final HorseTamingSnapshot horse) {
        final var at=horse.position();final var center=view.villageCenter();
        return TAMING_TYPES.contains(horse.typeKey()) && horse.adult() && !horse.tamed()
            && horse.owner().isEmpty() && horse.riders().isEmpty() && at.worldId().equals(view.world().getUID())
            && Math.abs(at.y()-center.getY())<=VillagerFarmSites.MAX_CLIMB
            && Math.hypot(at.x()-center.getX(),at.z()-center.getZ())<=VillagerHerdSurvey.RADIUS_BLOCKS;
    }

    static Reader paper() {
        final var shore=new VillagerLevelWay(VillagerQuarrySites.paper());
        return view->{
            final var world=view.world();final var center=view.villageCenter();
            if(!world.isChunkLoaded(center.getBlockX()>>4,center.getBlockZ()>>4)) { return List.of(); }
            return world.getNearbyEntities(center,VillagerHerdSurvey.RADIUS_BLOCKS,VillagerFarmSites.MAX_CLIMB,VillagerHerdSurvey.RADIUS_BLOCKS,
                entity->entity instanceof AbstractHorse && entity.isValid() && entity.customName()==null && !entity.isInWater()).stream()
                .filter(entity->!shore.besideDeepWater(world,entity.getLocation().getBlockX(),entity.getLocation().getBlockZ()))
                .sorted(java.util.Comparator.comparingDouble(entity->entity.getLocation().distanceSquared(center)))
                .limit(VillagerHerdSurvey.MAX_ANIMALS).map(org.bukkit.entity.Entity::getUniqueId).toList();
        };
    }
}
