package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPopulationIdentityPolicy}: guards first until the village keeps its
 * staffing ({@link VillagerGuardStaffing}), alternating night and day shifts, then civilian roles
 * by rotation, a miner right after the farmer and the merchant at the eighth bed; balanced gender and a stable
 * identity per bed; a replacement in a staffed village keeps the original trade even when there is no miner; and a
 * village filled under the earlier order keeps every role it has, its next new bed being the merchant's.
 */
final class VillagerPopulationIdentityPolicyTest {
    @Test
    void staffsGuardsFirstThenRotatesRolesBalancesGenderAndAlternatesShifts() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerPopulationIdentityPolicy policy = new VillagerPopulationIdentityPolicy();
        final List<VillageBedOwnerKey> roster = List.of(
            new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "farmer", "female"),
            new VillageBedOwnerKey(world.worldId(), 1, 64, 0, "forester", "female")
        );

        final VillagerPopulationProvision guard = policy.plan(
            world.location(2, 64, 0), roster, Set.of(), 1_000L
        );

        assertEquals("guard", guard.owner().professionId());
        assertEquals("male", guard.owner().genderId());
        assertEquals(VillagerScheduleKind.NIGHT_GUARD, guard.scheduleKind());
        assertEquals(guard.identityId(), policy.plan(
            world.location(2, 64, 0), roster, Set.of(), 2_000L
        ).identityId());

        final VillagerPopulationProvision second = policy.plan(
            world.location(3, 64, 0),
            List.of(roster.getFirst(), roster.getLast(), guard.owner()),
            Set.of(), 1_000L
        );
        assertEquals("guard", second.owner().professionId());
        assertEquals(VillagerScheduleKind.DAY_GUARD, second.scheduleKind());

        final VillagerPopulationProvision third = policy.plan(
            world.location(4, 64, 0),
            List.of(roster.getFirst(), roster.getLast(), guard.owner(), second.owner()),
            Set.of(), 1_000L
        );
        assertEquals("guard", third.owner().professionId());

        final VillagerPopulationProvision fourth = policy.plan(
            world.location(5, 64, 0),
            List.of(roster.getFirst(), roster.getLast(), guard.owner(), second.owner(), third.owner()),
            Set.of(), 1_000L
        );
        assertEquals("miner", fourth.owner().professionId(), "every village gets a miner after its farmer");
    }

    @Test
    void aVillageFilledBedByBedHasItsMerchantAtItsEighthBed() {
        // "Merchant earlier": "so a village has one from about its 8th bed. The role it displaces
        // arrives later." It stood eleventh among the civilians, the fifteenth bed with the guards.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerPopulationIdentityPolicy policy = new VillagerPopulationIdentityPolicy();
        final List<VillageBedOwnerKey> roster = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        for (int bed = 1; bed <= 16; bed++) {
            final VillagerPopulationProvision next = policy.plan(world.location(bed, 64, 0), roster, names, 1_000L);
            roster.add(next.owner());
            names.add(next.identityName());
        }
        assertEquals(List.of("guard", "guard", "guard", "farmer", "miner", "forester", "carpenter", "merchant", "baker",
            "weaver", "stone_mason", "blacksmith", "guard", "fisherman", "priest", "innkeeper"),
            roster.stream().map(VillageBedOwnerKey::professionId).toList());
    }

    @Test
    void aVillageFilledUnderTheEarlierOrderKeepsItsRolesAndItsNextNewBedIsTheMerchants() {
        // Stonefield on the test server, 2026-11-29: thirteen residents filled under the earlier order, no merchant among them.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<String> living = List.of("guard", "guard", "guard", "farmer", "miner", "forester", "carpenter", "baker",
            "weaver", "stone_mason", "blacksmith", "fisherman", "guard");
        final List<VillageBedOwnerKey> roster = new ArrayList<>();
        for (int bed = 0; bed < living.size(); bed++) {
            roster.add(new VillageBedOwnerKey(world.worldId(), bed, 64, 0, living.get(bed), bed % 2 == 0 ? "female" : "male"));
        }
        final VillagerPopulationProvision next = new VillagerPopulationIdentityPolicy().plan(
            world.location(living.size(), 64, 0), roster, Set.of(), 1_000L);
        assertEquals("merchant", next.owner().professionId(), "the fourteenth bed, which the earlier order gave a priest");
        // No living resident's role changes. A village of eight beds or more with no trader takes its merchant at the
        // bed of a dead civilian whose role comes after the merchant's ("At the next replacement");
        // every other death is replaced in the same trade.
        final Set<String> afterTheMerchant = Set.of("baker", "weaver", "stone_mason", "blacksmith", "fisherman");
        for (VillageBedOwnerKey deceased : roster) {
            final List<VillageBedOwnerKey> peers = roster.stream().filter(owner -> !owner.equals(deceased)).toList();
            final VillageBedOwnerKey replacement = VillagerGuardStaffing.replacementFor(deceased, peers);
            assertEquals(afterTheMerchant.contains(deceased.professionId()) ? "merchant" : deceased.professionId(),
                replacement.professionId(), deceased.professionId());
            assertEquals(deceased.bedSlotKey(), replacement.bedSlotKey(), "the same bed");
            assertEquals(deceased.genderId(), replacement.genderId());
        }
    }

    @Test
    void aVillageWithATraderOrFewerThanEightBedsKeepsTheDeadResidentsTrade() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<String> withTrader = List.of("guard", "guard", "guard", "farmer", "miner", "forester", "carpenter", "baker", "trader");
        final List<String> small = List.of("guard", "guard", "guard", "farmer", "miner", "forester", "baker");
        for (List<String> living : List.of(withTrader, small)) {
            final List<VillageBedOwnerKey> roster = new ArrayList<>();
            for (int bed = 0; bed < living.size(); bed++) {
                roster.add(new VillageBedOwnerKey(world.worldId(), bed, 64, 0, living.get(bed), bed % 2 == 0 ? "female" : "male"));
            }
            for (VillageBedOwnerKey deceased : roster) {
                final List<VillageBedOwnerKey> peers = roster.stream().filter(owner -> !owner.equals(deceased)).toList();
                assertEquals(deceased, VillagerGuardStaffing.replacementFor(deceased, peers), living.size() + " beds, " + deceased.professionId());
            }
        }
    }

    @Test
    void aVillageShortOfGuardsTakesAGuardBeforeAMerchant() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<String> living = List.of("guard", "guard", "farmer", "miner", "forester", "carpenter", "baker", "weaver", "fisherman");
        final List<VillageBedOwnerKey> roster = new ArrayList<>();
        for (int bed = 0; bed < living.size(); bed++) {
            roster.add(new VillageBedOwnerKey(world.worldId(), bed, 64, 0, living.get(bed), "male"));
        }
        final VillageBedOwnerKey baker = roster.get(6);
        assertEquals("guard", VillagerGuardStaffing.replacementFor(baker, roster.stream().filter(owner -> !owner.equals(baker)).toList()).professionId());
    }

    @Test
    void aStaffedVillageWithoutAMinerRetainsTheTradeAtTheOriginalBed() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<VillageBedOwnerKey> peers = List.of(
            new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "guard", "female"),
            new VillageBedOwnerKey(world.worldId(), 1, 64, 0, "guard", "male"),
            new VillageBedOwnerKey(world.worldId(), 2, 64, 0, "guard", "female"),
            new VillageBedOwnerKey(world.worldId(), 3, 64, 0, "farmer", "male")
        );
        for (String trade : List.of("weaver", "fisherman", "trader", "baker", "miner", "guard")) {
            final var deceased = new VillageBedOwnerKey(world.worldId(), 4, 64, 0, trade, "male");
            assertEquals(deceased, VillagerGuardStaffing.replacementFor(deceased, peers), trade);
        }
    }
}
