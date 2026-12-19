package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Animals;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Sheep;

/**
 * Finds the animals around a village that its livestock keepers tend, through bounded Paper
 * entity reads.
 *
 * <p>Animals are village facts, read as Villagers reads its fields and woods: every sheep, cow,
 * and pig ({@link VillagerLivestockKind}) within {@link #RADIUS_BLOCKS} of the village center in
 * loaded chunks, dry and within its height band ({@link VillagerAnimal#withinBand}), nor in or beside water deeper than a
 * body stands in ({@link VillagerLevelWay#besideDeepWater}; a re-read of an animal now at a lake's edge reads it gone), at most {@link #MAX_ANIMALS}, nearest first. {@link #read} re-reads one animal
 * by entity UUID before a keeper acts on it. Paper's entity reads only see loaded chunks, so
 * nothing here loads a chunk. Server-thread only.</p>
 */
public final class VillagerHerdSurvey {
    static final double RADIUS_BLOCKS = 32.0D;
    static final int MAX_ANIMALS = 64;

    /** Entity read boundary, replaceable in tests. */
    public interface HerdReader {
        /** @return the kept animals within a radius of a point */
        List<VillagerAnimal> animals(World world, Location center, double radius);

        /** @return one animal by entity UUID, empty when it is gone or not a kept animal */
        Optional<VillagerAnimal> animal(World world, UUID entityId);
    }

    private final HerdReader reader;
    /** Whether an animal stands in or beside water deeper than a body stands in, which no keeper is sent to. */
    private final VillagerLevelWay shore;

    /** Creates the production survey over Paper's live entities and blocks. */
    public VillagerHerdSurvey() {
        this(new PaperHerdReader(), new VillagerLevelWay(VillagerQuarrySites.paper()));
    }

    VillagerHerdSurvey(final HerdReader reader, final VillagerLevelWay shore) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.shore = Objects.requireNonNull(shore, "shore");
    }

    /** Whether a keeper may be sent to the animal: not at a lake's edge ({@link VillagerLevelWay#besideDeepWater}). */
    private boolean ashore(final World world, final VillagerAnimal animal) {
        return !this.shore.besideDeepWater(world, (int) Math.floor(animal.x()), (int) Math.floor(animal.z()));
    }

    /**
     * Finds the animals around a village.
     *
     * @param world loaded world
     * @param center village center whose chunk must be loaded
     * @return animals nearest the center first
     */
    public List<VillagerAnimal> observe(final World world, final Location center) {
        return this.observe(world, center, animal -> true);
    }

    /** Applies the caller's eligibility filter before the ordinary nearest-first survey limit. */
    List<VillagerAnimal> observe(final World world, final Location center,
                                         final java.util.function.Predicate<VillagerAnimal> matches) {
        if (world == null || center == null
            || !world.isChunkLoaded(center.getBlockX() >> 4, center.getBlockZ() >> 4)) {
            return List.of();
        }
        return this.reader.animals(world, center, RADIUS_BLOCKS).stream()
            .filter(matches)
            .filter(animal -> animal.withinBand(center.getY()))
            .filter(animal -> this.ashore(world, animal))
            .sorted(Comparator.comparingDouble(animal -> animal.horizontalDistanceSquared(center.getX(), center.getZ())))
            .limit(MAX_ANIMALS)
            .toList();
    }

    /**
     * Re-reads one animal.
     *
     * @param world world it was seen in
     * @param entityId its entity UUID
     * @return its current state, empty when it is gone
     */
    public Optional<VillagerAnimal> read(final World world, final UUID entityId) {
        return world == null ? Optional.empty() : this.reader.animal(world, entityId).filter(animal -> this.ashore(world, animal));
    }

    /** Reads Paper's live entities. */
    static final class PaperHerdReader implements HerdReader {
        @Override
        public List<VillagerAnimal> animals(final World world, final Location center, final double radius) {
            return world.getNearbyEntities(center, radius, radius / 2.0D, radius, entity -> entity instanceof Animals)
                .stream()
                .map(PaperHerdReader::describe)
                .flatMap(Optional::stream)
                .toList();
        }

        @Override
        public Optional<VillagerAnimal> animal(final World world, final UUID entityId) {
            final Entity entity = world.getEntity(entityId);
            return entity == null ? Optional.empty() : describe(entity);
        }

        private static Optional<VillagerAnimal> describe(final Entity entity) {
            if (!(entity instanceof Animals animal) || !animal.isValid()) {
                return Optional.empty();
            }
            final Optional<VillagerLivestockKind> kind =
                VillagerLivestockKind.forEntityType(animal.getType().getKey().toString());
            if (kind.isEmpty()) {
                return Optional.empty();
            }
            final boolean pet = animal.customName() != null || animal.isLeashed();
            final boolean breedable = !pet && animal.isAdult() && animal.canBreed() && !animal.isLoveMode();
            final boolean shearable = !pet && animal instanceof Sheep sheep && sheep.readyToBeSheared();
            final Optional<ItemKey> wool = animal instanceof Sheep sheep && sheep.getColor() != null
                ? Optional.of(new ItemKey("minecraft:" + sheep.getColor().name().toLowerCase(Locale.ROOT) + "_wool"))
                : Optional.empty();
            final Location location = animal.getLocation();
            return Optional.of(new VillagerAnimal(
                animal.getUniqueId(), kind.orElseThrow(), breedable, shearable, wool, location.getX(), location.getY(), location.getZ(),
                animal.isInWater(), !pet && animal.isAdult() && kind.orElseThrow()==VillagerLivestockKind.COW,
                kind.orElseThrow().mount() && animal.customName()==null && animal.isAdult()
            ));
        }
    }
}
