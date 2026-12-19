package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;

/**
 * Tells which of a village's surveyed features are new and which are gone, for the public village
 * events (Villagers API 2.4, {@code FEATURE_ADDED} and {@code FEATURE_LOST}).
 *
 * <p>{@link VillagerFeatureSurveys} hands each survey pass's sightings here. The first pass for a
 * village in this process is its baseline and reports nothing, so a restart does not announce every
 * bell and chest again (and changes made while the server was down are not reported). Afterwards a
 * bell, workstation or chest sighted for the first time is added, labeled once by
 * {@link VillagerVillageSnapshots.FeatureLabels} while its block is there; one no longer sighted is
 * lost only when its chunk is loaded, so a feature in an unloaded chunk is kept rather than reported
 * gone. Homestead sightings are left out: a bed coming or going is a resident event. A village that
 * leaves the capture is forgotten ({@link #retain}). Server-thread only.</p>
 */
final class VillagerFeatureChanges {
    private final VillagerVillageSnapshots.FeatureLabels labels;
    private final Map<String, Map<String, VillagerVillagePlace>> known = new HashMap<>();

    /**
     * Creates the tracker.
     *
     * @param labels plain labels for new features
     */
    VillagerFeatureChanges(final VillagerVillageSnapshots.FeatureLabels labels) {
        this.labels = Objects.requireNonNull(labels, "labels");
    }

    /**
     * Compares one survey pass with the village's last.
     *
     * @param villageKey the village
     * @param world its loaded world
     * @param sightings this pass's sightings
     * @return the features added and lost since the last pass, empty on the village's first pass
     */
    List<Change> observe(final String villageKey, final World world, final List<VillagerFeatureSighting> sightings) {
        final Map<String, VillagerVillagePlace> before = this.known.get(villageKey);
        final Map<String, VillagerVillagePlace> now = new LinkedHashMap<>();
        final List<Change> changes = new ArrayList<>();
        for (VillagerFeatureSighting sighting : sightings) {
            if (sighting.kind() == VillagerVillageFeatureKind.HOMESTEAD || !sighting.worldId().equals(world.getUID())) {
                continue;
            }
            final String key = sighting.kind() + "|" + sighting.x() + "," + sighting.y() + "," + sighting.z();
            final VillagerVillagePlace seen = before == null ? null : before.get(key);
            final VillagerVillagePlace place = seen != null ? seen : new VillagerVillagePlace(
                sighting.kind(), VillagerWorldPositions.blockCenter(world, sighting.x(), sighting.y(), sighting.z()),
                bounded(this.labels.label(sighting.kind(), world, sighting.x(), sighting.y(), sighting.z())), Optional.empty()
            );
            now.put(key, place);
            if (before != null && seen == null) {
                changes.add(new Change(place, true));
            }
        }
        if (before != null) {
            for (Map.Entry<String, VillagerVillagePlace> entry : before.entrySet()) {
                if (now.containsKey(entry.getKey())) {
                    continue;
                }
                final VillagerVillagePlace place = entry.getValue();
                if (world.isChunkLoaded((int) Math.floor(place.position().x()) >> 4, (int) Math.floor(place.position().z()) >> 4)) {
                    changes.add(new Change(place, false));
                } else {
                    now.put(entry.getKey(), place);
                }
            }
        }
        this.known.put(villageKey, now);
        return List.copyOf(changes);
    }

    /**
     * Forgets villages no longer captured.
     *
     * @param villages the villages to keep
     */
    void retain(final Set<String> villages) {
        this.known.keySet().retainAll(villages);
    }

    /** Forgets every village, so the next pass is a baseline again. */
    void clear() {
        this.known.clear();
    }

    private static String bounded(final String label) {
        return label.length() <= 64 ? label : label.substring(0, 64);
    }

    /**
     * One feature found or gone.
     *
     * @param place the feature as first seen
     * @param added true when found
     */
    record Change(VillagerVillagePlace place, boolean added) {
        /** Validates the place. */
        Change {
            Objects.requireNonNull(place, "place");
        }
    }
}
