package ai.epic.villagers.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerPopulationStatus;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerStatusLines}: the exact lines of {@code /epicaivillagers status}, which operators and
 * scripts read, for a quiet population, for one with replacements pending and a restore under way, and for one with residents
 * missing since an unpark, whom {@code park status} names in the same words.
 */
final class VillagerStatusLinesTest {
    @Test
    void aQuietPopulationIsOneLine() {
        assertEquals(List.of("Village residents: 12; pending replacements: 0; parking: active"),
            VillagerStatusLines.of(new VillagerPopulationStatus(12, List.of(), VillagerResidentParking.State.ACTIVE, 0, List.of())));
    }

    @Test
    void eachPendingReplacementIsALineWithItsLastRefusal() {
        final VillageBedOwnerKey bed = new VillageBedOwnerKey(VillagerCoreApiFixture.WORLD_ID, 4, 64, 8, "farmer", "female");
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), bed, VillagerScheduleKind.STANDARD, "Dot", "Eve", 0L, 60_000L, true);

        assertEquals(List.of(
            "Village residents: 3; pending replacements: 2; parking: restoring (2 restoring)",
            "- bed=" + VillagerCoreApiFixture.WORLD_ID + ":4:64:8 role=farmer gender=female deceased=Dot replacement=Eve started=true",
            "- bed=" + VillagerCoreApiFixture.WORLD_ID + ":4:64:8 role=farmer gender=female deceased=Dot replacement=Eve started=true"
                + " last_admission_refusal=replacement_bed_missing:No bed."
        ), VillagerStatusLines.of(new VillagerPopulationStatus(3, List.of(
            new VillagerPopulationStatus.Pending(debt, Optional.empty()),
            new VillagerPopulationStatus.Pending(debt, Optional.of("replacement_bed_missing:No bed."))
        ), VillagerResidentParking.State.RESTORING, 2, List.of())));
    }

    @Test
    void eachMissingResidentIsALineWithWhyAndWhenItIsTriedNext() {
        final VillagerResident ada = resident(4, "farmer", "Ada");
        final VillagerResident rhys = resident(6, "guard", "Rhys");
        final Instant since = Instant.parse("2026-12-22T10:15:30Z");
        final List<VillagerMissingResident> missing = List.of(
            new VillagerMissingResident(ada, 3, "safe_spawn_unavailable", since, 95L, false,
                Optional.of(VillagerCoreApiFixture.position(40.5D, 31.0D, -12.5D)), false, true),
            new VillagerMissingResident(ada, 10, "bed_claimed_by_player", since, 600L, false,
                Optional.of(VillagerCoreApiFixture.position(40.5D, 31.0D, -12.5D)), true, true),
            new VillagerMissingResident(rhys, 1, "world_unavailable", since, 0L, false, Optional.empty(), true, false),
            new VillagerMissingResident(rhys, 2, "world_unavailable", since, 0L, true, Optional.empty(), true, false));
        final String bed = VillagerCoreApiFixture.WORLD_ID.toString();
        final List<String> named = List.of(
            "- missing=Ada id=" + ada.identityId() + " role=farmer bed=" + bed + ":4:64:0 returns_to=minecraft:overworld 40,31,-13"
                + " why=safe_spawn_unavailable failed_tries=3 since=2026-12-22T10:15:30Z next_try=in 95 s goods=kept",
            "- missing=Ada id=" + ada.identityId() + " role=farmer bed=" + bed + ":4:64:0 returns_to=minecraft:overworld 40,31,-13 or its bed"
                + " why=bed_claimed_by_player failed_tries=10 since=2026-12-22T10:15:30Z next_try=in 600 s goods=kept",
            "- missing=Rhys id=" + rhys.identityId() + " role=guard bed=" + bed + ":6:64:0 returns_to=its bed"
                + " why=world_unavailable failed_tries=1 since=2026-12-22T10:15:30Z next_try=due goods=none",
            "- missing=Rhys id=" + rhys.identityId() + " role=guard bed=" + bed + ":6:64:0 returns_to=its bed"
                + " why=world_unavailable failed_tries=2 since=2026-12-22T10:15:30Z next_try=under way goods=none");

        final List<String> status = VillagerStatusLines.of(
            new VillagerPopulationStatus(5, List.of(), VillagerResidentParking.State.ACTIVE, 1, missing));
        assertEquals("Village residents: 5; pending replacements: 0; parking: active (1 restoring); missing since an unpark: 4", status.getFirst());
        assertEquals(named, status.subList(1, status.size()));

        final List<String> parkStatus = VillagerStatusLines.missing(missing);
        assertEquals("Missing since an unpark: 4. Each keeps its bed and is tried again while a player is online: where it stood, and from "
            + "try 10 on, after about an hour, at its bed as well. Make room at its place, or give its bed to a new character with recover.",
            parkStatus.getFirst());
        assertEquals(named, parkStatus.subList(1, parkStatus.size()));
        assertEquals(List.of(), VillagerStatusLines.missing(List.of()), "nothing is said when nobody is missing");
    }

    private static VillagerResident resident(final int bedX, final String role, final String name) {
        return new VillagerResident(new VillageBedOwnerKey(VillagerCoreApiFixture.WORLD_ID, bedX, 64, 0, role, "female"), UUID.randomUUID(), name,
            VillagerScheduleKind.STANDARD, 0L);
    }
}
