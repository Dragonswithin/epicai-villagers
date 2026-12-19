package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerPlaceOption;
import ai.epic.villagers.api.VillagerRequestPlace;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.role.VillagerProfessionDisplayName;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.Location;

/**
 * Resolves the places a resident request may send a resident to ({@link VillagerRequestPlace}) and
 * lists the ones valid now with plain labels for {@code VillagerRequestService.offer}.
 *
 * <p>A feature place is the nearest feature of that kind in the resident's own village, from the
 * {@link VillagerVillageFeatureCatalog} the feature survey fills; home is the doorstep of the
 * resident's own bed, resolved as the walk home resolves it; another resident is the grounded stance of where it stands
 * in the latest capture ({@link VillagerBodyStance}), in the same world and village, none when it stands over no floor. Free coordinates are never a place. Labels are
 * short English for a language model. Reads loaded blocks only. Server-thread only.</p>
 */
public final class VillagerRequestPlaces {
    /** Most other residents listed as places. */
    static final int MAX_RESIDENT_PLACES = 16;

    private static final Map<VillagerVillageFeatureKind, String> FEATURE_LABELS = Map.of(
        VillagerVillageFeatureKind.MEETING_WELL, "the village bell",
        VillagerVillageFeatureKind.WORKSTATION, "the nearest workstation",
        VillagerVillageFeatureKind.STORAGE, "the nearest village chest"
    );
    private static final List<VillagerVillageFeatureKind> FEATURE_ORDER = List.of(
        VillagerVillageFeatureKind.MEETING_WELL, VillagerVillageFeatureKind.WORKSTATION, VillagerVillageFeatureKind.STORAGE
    );

    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerVillageFeatureCatalog.StandpointResolver resolver;

    /**
     * Creates the resolver.
     *
     * @param catalog surveyed village features
     * @param resolver stand points beside a bed
     */
    public VillagerRequestPlaces(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerVillageFeatureCatalog.StandpointResolver resolver
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    /**
     * Lists the places a resident can be sent to now.
     *
     * @param view the resident
     * @param capture the latest capture
     * @return feature places, home, then the nearest other residents of its village
     */
    public List<VillagerPlaceOption> options(final VillagerResidentView view, final VillagerResidentCapture capture) {
        final List<VillagerPlaceOption> options = new ArrayList<>();
        for (VillagerVillageFeatureKind kind : FEATURE_ORDER) {
            if (!this.catalog.features(view.villageKey(), kind).isEmpty()) {
                options.add(new VillagerPlaceOption(new VillagerRequestPlace.Feature(kind), FEATURE_LABELS.get(kind)));
            }
        }
        if (this.home(view).isPresent()) {
            options.add(new VillagerPlaceOption(new VillagerRequestPlace.Home(), "home"));
        }
        this.neighbours(view, capture).stream().limit(MAX_RESIDENT_PLACES).forEach(other -> options.add(new VillagerPlaceOption(
            new VillagerRequestPlace.Resident(other.resident().identityId()), label(other)
        )));
        return List.copyOf(options);
    }

    /**
     * Resolves a place to the stand point the resident walks to.
     *
     * @param place the requested place
     * @param view the resident
     * @param capture the latest capture
     * @return the stand point, or empty when the place is not valid for the resident now
     */
    public Optional<Location> resolve(
        final VillagerRequestPlace place,
        final VillagerResidentView view,
        final VillagerResidentCapture capture
    ) {
        return switch (place) {
            case VillagerRequestPlace.Feature feature -> this.catalog.features(view.villageKey(), feature.kind()).stream()
                .filter(found -> view.position() != null && found.worldId().equals(view.world().getUID()))
                .min(Comparator.comparingDouble(found -> found.target().distanceSquared(view.position())))
                .map(VillagerVillageFeatureCatalog.Feature::target);
            case VillagerRequestPlace.Home home -> this.home(view);
            case VillagerRequestPlace.Resident resident -> this.neighbours(view, capture).stream()
                .filter(other -> other.resident().identityId().equals(resident.identityId()))
                .findFirst()
                // Its grounded stance, never its live point: a body in mid-jump or over a dip stands over no cell.
                .flatMap(other -> VillagerBodyStance.of(other.position()));
        };
    }

    private Optional<Location> home(final VillagerResidentView view) {
        final VillageBedOwnerKey owner = view.resident().owner();
        return Optional.ofNullable(this.resolver.resolve(
            VillagerVillageFeatureKind.HOMESTEAD, view.world(), owner.bedX(), owner.bedY(), owner.bedZ()
        ));
    }

    /** Other residents of the village standing in the resident's world, nearest first. */
    private List<VillagerResidentView> neighbours(final VillagerResidentView view, final VillagerResidentCapture capture) {
        if (view.position() == null) {
            return List.of();
        }
        return capture.residents().stream()
            .filter(other -> !other.actorId().equals(view.actorId()) && other.villageKey().equals(view.villageKey()))
            .filter(other -> other.position() != null && other.world().equals(view.world()))
            .sorted(Comparator.comparingDouble(other -> other.position().distanceSquared(view.position())))
            .toList();
    }

    private static String label(final VillagerResidentView other) {
        final String label = other.resident().identityName() + " the "
            + VillagerProfessionDisplayName.displayName(other.professionId()).toLowerCase(java.util.Locale.ROOT);
        return label.length() <= 64 ? label : label.substring(0, 64);
    }
}
