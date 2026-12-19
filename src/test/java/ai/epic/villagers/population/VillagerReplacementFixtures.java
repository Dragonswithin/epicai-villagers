package ai.epic.villagers.population;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.storage.VillagerDatabase;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Test support: builds a {@link VillagerReplacementCoordinator} over Core fakes for tests outside this package,
 * whose constructor is not theirs to call, so that an owner in another package can be run together with the real
 * replacement path. No players' beds are claimed, no debts are stored beforehand, and the clock stands at 1.
 */
public final class VillagerReplacementFixtures {
    private VillagerReplacementFixtures() {
    }

    /**
     * @param core the Core fakes
     * @param roster the residents
     * @param database the test database, for the debts
     * @param worlds resolves a world by id
     * @param observer told of deaths and replacements
     * @return the coordinator
     */
    public static VillagerReplacementCoordinator coordinator(
        final VillagerCoreApiFixture core, final VillagerResidentRoster roster, final VillagerDatabase database,
        final Function<java.util.UUID, World> worlds, final VillagerResidentObserver observer
    ) {
        return new VillagerReplacementCoordinator(
            Logger.getLogger("test"), core.actors, roster, new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), worlds, () -> 1L, observer,
            new VillagerPlayerBedClaims(List::of, () -> 0L), core.survey, core.perception, Map.of()
        );
    }
}
