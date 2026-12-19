package ai.epic.villagers.service;

import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.role.VillagerProfessionDisplayName;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Map;

/**
 * Projects roster residents into public {@link VillagerResidentProfile}s with roster-level
 * village keys.
 *
 * <p>The village key is the connected cluster of every recorded bed within 80 blocks
 * ({@link VillagerVillageClusterSupport#clusterKeys}), computed over the whole roster on each
 * projection so a profile is consistent with the roster at that instant. Server-thread only,
 * because the roster is.</p>
 */
public final class VillagerResidentProfiles {
    private final VillagerResidentRoster roster;

    /**
     * Binds the roster to project from.
     *
     * @param roster durable resident roster
     */
    public VillagerResidentProfiles(final VillagerResidentRoster roster) {
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
    }

    /** @return every roster resident as a profile, ordered by bed slot */
    public List<VillagerResidentProfile> all() {
        final List<VillagerResident> residents = this.roster.all();
        final Map<String, String> villages = villageKeys(residents);
        return residents.stream()
            .map(resident -> profile(resident, villages.get(resident.bedSlotKey())))
            .toList();
    }

    /**
     * Projects one roster resident.
     *
     * @param resident roster row, which need not be in the roster any more
     * @return its profile with the village key the current roster gives its bed
     */
    public VillagerResidentProfile of(final VillagerResident resident) {
        final List<VillagerResident> residents = new java.util.ArrayList<>(this.roster.all());
        if (residents.stream().noneMatch(row -> row.bedSlotKey().equals(resident.bedSlotKey()))) {
            residents.add(resident);
        }
        return profile(resident, villageKeys(residents).get(resident.bedSlotKey()));
    }

    private static Map<String, String> villageKeys(final List<VillagerResident> residents) {
        final List<VillageBedOwnerKey> owners = residents.stream()
            .map(VillagerResident::owner)
            .toList();
        return VillagerVillageClusterSupport.clusterKeys(owners);
    }

    private static VillagerResidentProfile profile(
        final VillagerResident resident,
        final String villageKey
    ) {
        return new VillagerResidentProfile(
            resident.identityId(),
            resident.identityName(),
            resident.actorId(),
            resident.owner().ownerKey(),
            resident.owner().bedSlotKey(),
            resident.owner().professionId(),
            VillagerProfessionDisplayName.displayName(resident.owner().professionId()),
            resident.owner().genderId(),
            resident.scheduleKind(),
            villageKey,
            resident.createdAtMillis()
        );
    }
}
