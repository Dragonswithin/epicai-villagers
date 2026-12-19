package ai.epic.villagers.population;

import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.runtime.VillagerTraderRule;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * How many guards a village keeps: one for every {@link #BEDS_PER_GUARD} beds, and never fewer
 * than {@link #MINIMUM_GUARDS}: two archers for the gather building's roof and one for its door
 * in a raid (after raids in which two guards fought apart and died; first set at
 * two on 2026-10-20 so a guard is on duty on each shift). A village never has more guards than
 * beds.
 *
 * <p>{@link #nextBedGuards} decides whether a bed joining a village, or a dead resident's bed
 * filled again, takes a guard: population fill asks it for each new bed, and death replacement
 * asks it for a civilian's bed with the dead resident left out, so a village short of guards
 * reaches the rule as its civilians are replaced ({@link #replacementFor}, over the bed's village
 * as {@link #villagePeers} finds it). Once staffed, the village keeps the profession at the bed,
 * with one exception: a village of {@link VillagerPopulationIdentityPolicy#MERCHANT_BED} beds or more that
 * has no trader takes a merchant at the bed of a dead civilian whose role comes after the merchant in the
 * order roles are filled ("At the next replacement"), since a role is fixed when a bed is
 * first filled and a village filled under the earlier order would otherwise never have one.
 * Already recorded deaths keep the successor chosen when the debt was written. Bukkit-free.</p>
 */
public final class VillagerGuardStaffing {
    /** Beds each guard covers. */
    public static final int BEDS_PER_GUARD = 4;
    /** Guards every village with at least three beds keeps: two roof archers and a door guard. */
    public static final int MINIMUM_GUARDS = 3;
    private VillagerGuardStaffing() {
    }

    /**
     * Returns how many guards a village of some size keeps.
     *
     * @param beds the village's beds
     * @return one per {@link #BEDS_PER_GUARD} beds, at least {@link #MINIMUM_GUARDS}, at most the
     *     beds
     */
    public static int wantedGuards(final int beds) {
        if (beds <= 0) {
            return 0;
        }
        return Math.min(beds, Math.max(MINIMUM_GUARDS, (beds + BEDS_PER_GUARD - 1) / BEDS_PER_GUARD));
    }

    /**
     * Counts the guards among a village's beds.
     *
     * @param owners the village's bed owners
     * @return those whose role is a guard role
     */
    public static int guards(final Collection<VillageBedOwnerKey> owners) {
        return (int) owners.stream()
            .filter(owner -> VillagerRolePolicyCatalog.isGuardRole(owner.professionId()))
            .count();
    }

    /**
     * Reports whether one more bed in a village should be a guard's.
     *
     * @param others the village's other beds
     * @return true while the village, with that bed, would have fewer guards than it keeps
     */
    public static boolean nextBedGuards(final Collection<VillageBedOwnerKey> others) {
        return guards(others) < wantedGuards(others.size() + 1);
    }

    /**
     * Chooses who fills a dead character's bed: a guard when the character was a civilian and the
     * village, without it, is short of guards; otherwise a merchant when the village has
     * {@link VillagerPopulationIdentityPolicy#MERCHANT_BED} beds or more, none of its other beds is a trader's, and
     * the character's role comes after the merchant in the order roles are filled ("At the next
     * replacement": "its replacement is a merchant. No living resident changes."; live 2026-11-29 on the test server,
     * villages of 13 and 9 residents had no merchant and no trader set out all day). Every other replacement
     * keeps the original role.
     *
     * @param deceased the dead character's owner key
     * @param peers the village's other beds
     * @return the replacement's owner key, the same bed slot and gender
     */
    public static VillageBedOwnerKey replacementFor(
        final VillageBedOwnerKey deceased,
        final Collection<VillageBedOwnerKey> peers
    ) {
        if (VillagerRolePolicyCatalog.isGuardRole(deceased.professionId())) {
            return deceased;
        }
        final String role;
        if (nextBedGuards(peers)) {
            role = VillagerPopulationIdentityPolicy.GUARD_ROLE;
        } else if (peers.size() + 1 >= VillagerPopulationIdentityPolicy.MERCHANT_BED
                && VillagerPopulationIdentityPolicy.afterMerchant(deceased.professionId())
                && peers.stream().noneMatch(peer -> VillagerTraderRule.TRADER_ROLES.contains(peer.professionId()))) {
            role = VillagerPopulationIdentityPolicy.MERCHANT_ROLE;
        } else {
            return deceased;
        }
        return new VillageBedOwnerKey(
            deceased.worldUuid(), deceased.bedX(), deceased.bedY(), deceased.bedZ(), role, deceased.genderId()
        );
    }

    /**
     * Finds the other beds of a bed's village, clustered as the runtime clusters villages.
     *
     * @param bed the bed
     * @param beds every known bed; the bed itself may be among them
     * @return the beds sharing its village, without it
     */
    public static List<VillageBedOwnerKey> villagePeers(
        final VillageBedOwnerKey bed,
        final Collection<VillageBedOwnerKey> beds
    ) {
        final List<VillageBedOwnerKey> all = new ArrayList<>();
        beds.stream().filter(owner -> !owner.bedSlotKey().equals(bed.bedSlotKey())).forEach(all::add);
        all.add(bed);
        final Map<String, String> clusters = VillagerVillageClusterSupport.clusterKeys(all);
        final String village = clusters.getOrDefault(bed.bedSlotKey(), bed.bedSlotKey());
        return all.stream()
            .filter(owner -> !owner.bedSlotKey().equals(bed.bedSlotKey()))
            .filter(owner -> village.equals(clusters.getOrDefault(owner.bedSlotKey(), owner.bedSlotKey())))
            .toList();
    }
}
