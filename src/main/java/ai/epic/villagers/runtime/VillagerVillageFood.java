package ai.epic.villagers.runtime;

import java.util.Objects;

/**
 * What a village has to feed itself with, as {@link VillagerFoodReport} counted it: the numbers behind its food line in
 * {@code /epicaivillagers plan} and the {@code food} part of the AI tools' {@code village} operation. Counts of chests and
 * fields are of loaded chunks only; {@link #chestsUnread} and {@link VillagerFarmWorkCoordinator.FieldCounts#loaded} say how
 * much was not read, and {@link #bodiesRead} how many residents' pockets were. Immutable.
 *
 * @param residents its residents in the capture
 * @param working those in their working hours, on duty or in their active phase
 * @param homeward those off duty on their way home
 * @param bodiesRead residents whose carried items Core could read
 * @param farmers residents who farm for it
 * @param atTheEdge residents at the edge of starving, asleep or awake
 * @param starving awake residents who starve with no food carried
 * @param carriedFood food items its residents carry
 * @param chestFood food items in its read chests
 * @param chestWheat wheat in its read chests
 * @param chests its storage chests
 * @param chestsUnread those of them not loaded
 * @param fields how its field cells stand
 * @param plots farm plots laid out
 * @param plotsBuilt farm plots built
 * @param hoes hoes its farmers carry or its read chests hold
 * @param hoesElsewhere hoes in the pockets of its residents who do not farm
 * @param crafters residents who craft tools for it
 * @param seeds seed items its farmers carry or its read chests hold
 * @param wood logs, planks and sticks its residents carry or its read chests hold
 * @param lacksFirst the first gap on the way from ground to bread ({@link VillagerFoodReport#lacks})
 */
public record VillagerVillageFood(
    int residents,
    int working,
    int homeward,
    int bodiesRead,
    int farmers,
    int atTheEdge,
    int starving,
    int carriedFood,
    int chestFood,
    int chestWheat,
    int chests,
    int chestsUnread,
    VillagerFarmWorkCoordinator.FieldCounts fields,
    int plots,
    int plotsBuilt,
    int hoes,
    int hoesElsewhere,
    int crafters,
    int seeds,
    int wood,
    String lacksFirst
) {
    /** Requires the counted fields and the named gap. */
    public VillagerVillageFood {
        Objects.requireNonNull(fields, "fields");
        Objects.requireNonNull(lacksFirst, "lacksFirst");
    }
}
