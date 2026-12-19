package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Builds the public village snapshot (Villagers API 2.4, {@code VillagerResidentService.village}):
 * what Villagers knows of one village now, for a consumer scoping what its residents may know.
 *
 * <p>The center and extent are the village's {@link VillagerDefendedArea} from the latest capture,
 * the alarm comes from the village alert, features from the {@link VillagerVillageFeatureCatalog}
 * the survey fills (bell, workstations, storage; homestead sightings are left to the residents),
 * the gather building from {@link VillagerGatherBuildings}, and a homestead for every recorded
 * resident of the village, from its bed-slot owner key, so residents whose bodies are unloaded
 * have homes too, and the name a consumer stored for the village (API 2.14). Features are labeled by {@link FeatureLabels}; on Paper a workstation or chest
 * is named for its block. A village no observed resident lives in is {@code NOT_FOUND
 * village_not_found}. Reads loaded blocks only. Server-thread only.</p>
 */
public final class VillagerVillageSnapshots {
    private static final List<VillagerVillageFeatureKind> FEATURE_ORDER = List.of(
        VillagerVillageFeatureKind.MEETING_WELL, VillagerVillageFeatureKind.WORKSTATION, VillagerVillageFeatureKind.STORAGE
    );

    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerVillageFeatureCatalog catalog;
    private final Function<String, Optional<SurveyedBuilding>> gatherBuildings;
    private final Supplier<Set<String>> alarmed;
    private final FeatureLabels labels;
    private final Function<String, Optional<String>> names;

    /**
     * Creates the builder.
     *
     * @param capture the latest capture
     * @param catalog surveyed village features
     * @param gatherBuildings each village's chosen gather building
     * @param alarmed villages whose alarm is up
     * @param labels plain labels for features
     * @param names the name a consumer stored for a village, if any (Villagers API 2.14)
     */
    public VillagerVillageSnapshots(
        final Supplier<VillagerResidentCapture> capture,
        final VillagerVillageFeatureCatalog catalog,
        final Function<String, Optional<SurveyedBuilding>> gatherBuildings,
        final Supplier<Set<String>> alarmed,
        final FeatureLabels labels,
        final Function<String, Optional<String>> names
    ) {
        this.names = Objects.requireNonNull(names, "names");
        this.capture = Objects.requireNonNull(capture, "capture");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.gatherBuildings = Objects.requireNonNull(gatherBuildings, "gatherBuildings");
        this.alarmed = Objects.requireNonNull(alarmed, "alarmed");
        this.labels = Objects.requireNonNull(labels, "labels");
    }

    /**
     * Builds one village's snapshot.
     *
     * @param villageKey the village
     * @param residents every recorded resident of the village, for its homesteads
     * @return the snapshot, {@code UNAVAILABLE resident_capture_incomplete} before the first
     *     complete pass, or {@code NOT_FOUND village_not_found}
     */
    public ApiResult<VillagerVillageSnapshot> snapshot(final String villageKey, final List<VillagerResidentProfile> residents) {
        final VillagerResidentCapture current = this.capture.get();
        if (!current.complete()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete",
                "Villagers has not completed a reconciliation pass against Core yet.");
        }
        final VillagerResidentCapture.Village village = current.villages().get(villageKey);
        if (village == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "No observed resident lives in that village.");
        }
        final World world = village.world();
        final Location center = village.center();
        final List<VillagerVillagePlace> places = new ArrayList<>();
        for (VillagerVillageFeatureKind kind : FEATURE_ORDER) {
            this.catalog.features(villageKey, kind).stream()
                .filter(feature -> feature.worldId().equals(world.getUID()))
                .sorted(Comparator.comparingDouble(feature -> feature.target().distanceSquared(center)))
                .forEach(feature -> places.add(new VillagerVillagePlace(
                    kind, VillagerWorldPositions.blockCenter(world, feature.x(), feature.y(), feature.z()),
                    bounded(this.labels.label(kind, world, feature.x(), feature.y(), feature.z())), Optional.empty()
                )));
        }
        for (VillagerResidentProfile resident : residents) {
            VillageBedOwnerKey.parse(resident.ownerKey())
                .filter(bed -> bed.worldUuid().equals(world.getUID()))
                .ifPresent(bed -> places.add(new VillagerVillagePlace(
                    VillagerVillageFeatureKind.HOMESTEAD, VillagerWorldPositions.blockCenter(world, bed.bedX(), bed.bedY(), bed.bedZ()),
                    bounded(resident.identityName() + "'s home"), Optional.of(resident.identityId())
                )));
        }
        final VillagerDefendedArea area = village.defendedArea();
        return ApiResult.success(new VillagerVillageSnapshot(
            villageKey, VillagerWorldPositions.of(center), area.radiusBlocks(), area.heightBlocks(),
            this.alarmed.get().contains(villageKey), places,
            this.gatherBuildings.apply(villageKey).map(VillagerVillageSnapshots::middle), current.capturedTick(),
            this.names.apply(villageKey)
        ));
    }

    /**
     * Labels features on Paper: the bell is {@code the village bell}; a workstation, chest or barrel
     * is named for its block, such as {@code a smithing table}.
     *
     * @return the labels
     */
    public static FeatureLabels paper() {
        return (kind, world, x, y, z) -> kind == VillagerVillageFeatureKind.MEETING_WELL
            ? "the village bell"
            : article(world.getBlockAt(x, y, z).getType().getKey().getKey().replace('_', ' '));
    }

    /**
     * A block name with its indefinite article.
     *
     * @param name lowercase name such as {@code smithing table}
     * @return {@code a smithing table} or {@code an anvil}
     */
    static String article(final String name) {
        final String lower = name.toLowerCase(Locale.ROOT);
        return ("aeiou".indexOf(lower.isEmpty() ? 'x' : lower.charAt(0)) >= 0 ? "an " : "a ") + lower;
    }

    private static WorldPosition middle(final SurveyedBuilding building) {
        final WorldPosition low = building.minimum();
        final WorldPosition high = building.maximum();
        return new WorldPosition(low.worldId(), low.worldKey(), (low.x() + high.x()) / 2.0D, low.y(),
            (low.z() + high.z()) / 2.0D, 0.0F, 0.0F);
    }

    private static String bounded(final String label) {
        return label.length() <= 64 ? label : label.substring(0, 64);
    }

    /** Names a surveyed feature in plain English. */
    @FunctionalInterface
    public interface FeatureLabels {
        /**
         * Labels one feature.
         *
         * @param kind the feature's kind
         * @param world its world
         * @param x focus block X
         * @param y focus block Y
         * @param z focus block Z
         * @return a short label such as {@code a chest}
         */
        String label(VillagerVillageFeatureKind kind, World world, int x, int y, int z);
    }
}
