package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDirtPitSites}: a site is level dirt or grass beyond the village's
 * defended area; a candidate with something a person made within twelve blocks is reported to be
 * remembered and the next is taken; ground that is not read, not level, not dirt, inside another
 * village's area or within eight blocks of a named box gives no site; and a village with a pit
 * sites its next beside it. A village whose candidates are all read and none of them dirt ground sites a sand pit; one
 * dirt square, or one candidate not read, keeps it to dirt.
 */
final class VillagerDirtPitSitesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, String> blocks = new HashMap<>();
    private final Map<String, Integer> surfaces = new HashMap<>();
    private boolean loaded = true;
    /** Ground topped by sand everywhere, as round Sandwall. */
    private boolean desert;
    private final VillagerDirtPitSites sites = new VillagerDirtPitSites(new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World groundWorld, final int x, final int z) {
            return VillagerDirtPitSitesTest.this.loaded
                ? Optional.of(VillagerDirtPitSitesTest.this.surfaces.getOrDefault(x + "," + z, 64)) : Optional.empty();
        }

        @Override
        public Optional<String> key(final World groundWorld, final int x, final int y, final int z) {
            final String set = VillagerDirtPitSitesTest.this.blocks.get(x + "," + y + "," + z);
            final int top = VillagerDirtPitSitesTest.this.surfaces.getOrDefault(x + "," + z, 64);
            return Optional.of(set != null ? set : y > top ? "minecraft:air"
                : VillagerDirtPitSitesTest.this.desert ? "minecraft:sand" : y == top ? "minecraft:grass_block" : "minecraft:dirt");
        }
    });

    @Test
    void takesLevelGrassBeyondTheDefendedArea() {
        final VillagerDirtPitSites.Choice choice = this.choose(this.around(List.of(), List.of(), Set.of()));
        final int[] site = choice.site().orElseThrow();
        assertEquals(64, site[1]);
        final double out = Math.hypot(site[0] + 2 - 0, site[2] + 2 - 0);
        assertTrue(out > 48.0D, "outside the defended area, at " + out);
        assertTrue(choice.refused().isEmpty());
    }

    @Test
    void aCandidateBesideSomethingMadeIsRefusedAndTheNextIsTaken() {
        final int[] first = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        this.blocks.put((first[0] - 10) + ",65," + first[2], "minecraft:oak_planks");
        final VillagerDirtPitSites.Choice refused = this.choose(this.around(List.of(), List.of(), Set.of()));
        assertTrue(refused.site().isEmpty());
        assertEquals(VillagerDirtPitSites.key(this.world.world(), first[0], first[2]), refused.refused().orElseThrow());
        assertTrue(refused.why().orElseThrow().startsWith("minecraft:oak_planks at "), refused.why().orElseThrow());

        final int[] next = this.choose(this.around(List.of(), List.of(), Set.of(refused.refused().orElseThrow()))).site().orElseThrow();
        assertFalse(next[0] == first[0] && next[2] == first[2]);
    }

    @Test
    void aVillageWithNoDirtGroundSitesASandPit() {
        // Minds, 2026-11-14, as director: Sandwall in desert had no dirt pit and no frame block a hand could gather.
        this.desert = true;
        final VillagerDirtPitSites.Choice first = this.choose(this.around(List.of(), List.of(), Set.of()));
        // Dry grass beside it is open country (the test server, 2026-11-14: Sandwall's first site was refused for it).
        this.blocks.put((first.site().orElseThrow()[0] - 5) + ",65," + first.site().orElseThrow()[2], "minecraft:short_dry_grass");
        final VillagerDirtPitSites.Choice sand = this.choose(this.around(List.of(), List.of(), Set.of()));
        assertTrue(sand.site().isPresent());
        assertEquals(first.site().orElseThrow()[0], sand.site().orElseThrow()[0]);
        assertEquals("minecraft:sand", sand.top());

        // One square of grass among them is dirt ground: only that is taken, as a dirt pit.
        final int[] grass = sand.site().orElseThrow();
        for (int dx = 0; dx < VillagerDirtPitLayout.SIDE; dx++) {
            for (int dz = 0; dz < VillagerDirtPitLayout.SIDE; dz++) {
                this.blocks.put((grass[0] + dx) + ",64," + (grass[2] + dz), "minecraft:grass_block");
            }
        }
        final VillagerDirtPitSites.Choice dirt = this.choose(this.around(List.of(), List.of(), Set.of()));
        assertEquals(VillagerDirtPitLayout.DROP, dirt.top());
        assertEquals(grass[0], dirt.site().orElseThrow()[0]);
        assertEquals(grass[2], dirt.site().orElseThrow()[2]);
    }

    @Test
    void aVillageWhoseRepairsWaitOnSandOrGravelSitesAPitOfItAmongDirtGround() {
        // in the question dialog: sand, clay, gravel and diorite "Dig them naturally" from the nearest natural
        // deposit, like the dirt pit. Live on the test server Stonefield's ground stayed short of 12 sand with no supplier.
        final int[] first = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        for (int dx = 0; dx < VillagerDirtPitLayout.SIDE; dx++) {
            for (int dz = 0; dz < VillagerDirtPitLayout.SIDE; dz++) {
                this.blocks.put((first[0] + dx) + ",64," + (first[2] + dz), "minecraft:gravel");
            }
        }
        final int[] dirt = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        assertFalse(dirt[0] == first[0] && dirt[2] == first[2], "the ordinary choice takes dirt ground");
        final VillagerDirtPitSites.Choice gravel = this.sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(),
            this.around(List.of(), List.of(), Set.of()), null, "v", 0L, Optional.of("minecraft:gravel"));
        assertEquals("minecraft:gravel", gravel.top());
        assertEquals(first[0], gravel.site().orElseThrow()[0]);
        assertEquals("minecraft:gravel", VillagerDirtPitLayout.drop(gravel.top()), "its own ground is gravel");
        final VillagerDirtPitSites.Choice sand = this.sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(),
            this.around(List.of(), List.of(), Set.of()), null, "v", 0L, Optional.of("minecraft:sand"));
        assertTrue(sand.site().isEmpty(), "no sand ground near: no pit");
        assertTrue(sand.why().orElseThrow().contains("not topped by sand"), sand.why().orElseThrow());
        assertEquals(0, sand.unread(), "every candidate read: the village may wait a day before looking again");
    }

    @Test
    void groundThatIsNotReadLevelOrDirtGivesNoSite() {
        this.loaded = false;
        final VillagerDirtPitSites.Choice unread = this.choose(this.around(List.of(), List.of(), Set.of()));
        assertTrue(unread.site().isEmpty());
        assertTrue(unread.refused().isEmpty());
        assertTrue(unread.why().orElseThrow().contains(" not read yet"), "a look that finds nothing says why: " + unread.why());
        assertTrue(unread.unread() > 0, "reads queued: the look is not the last word, so a sand look is not put off a day");
        this.loaded = true;
        final int[] first = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        this.surfaces.put(first[0] + "," + first[2], 67);
        final int[] other = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        assertFalse(other[0] == first[0] && other[2] == first[2], "a three-block rise is not level");
        this.surfaces.clear();
        this.blocks.put(first[0] + ",64," + first[2], "minecraft:stone");
        final int[] third = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        assertFalse(third[0] == first[0] && third[2] == first[2], "stone on top is not a dirt pit's ground");
    }

    @Test
    void keepsOutOfEveryVillagesAreaAndClearOfNamedBoxesAndBesideItsOwnPits() {
        final int[] first = this.choose(this.around(List.of(), List.of(), Set.of())).site().orElseThrow();
        final VillagerDefendedArea neighbour = new VillagerDefendedArea(new Location(this.world.world(), first[0], 64, first[2]), 48.0D, 24.0D);
        final int[] moved = this.choose(this.around(List.of(neighbour), List.of(), Set.of())).site().orElseThrow();
        assertTrue(Math.hypot(moved[0] - first[0], moved[2] - first[2]) > 40.0D, "not inside the other village's area");

        final int[] clear = this.choose(this.around(List.of(), List.of(new int[] {first[0] + 10, first[2], first[0] + 12, first[2] + 2}),
            Set.of())).site().orElseThrow();
        assertFalse(clear[0] == first[0] && clear[2] == first[2], "five blocks from a farm plot is too near");

        final VillagerDirtPitStore.Pit dug = new VillagerDirtPitStore.Pit(0, this.world.worldId(), first[0], first[2], 64, 60, 0, true, VillagerDirtPitLayout.DROP);
        final VillagerDirtPitSites.Choice beside = this.sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(),
            new VillagerDirtPitSites.Around(List.of(this.own()), List.of(), List.of(dug), new HashSet<>()));
        final int[] second = beside.site().orElseThrow();
        assertEquals(VillagerDirtPitLayout.SIDE + 2, Math.abs(second[0] - first[0]) + Math.abs(second[2] - first[2]), "beside the first");
        assertEquals(3, VillagerDirtPitSites.gap(0, 0, 4, 4, 8, 0, 9, 4));
        assertEquals(0, VillagerDirtPitSites.gap(0, 0, 4, 4, 5, 0, 9, 4));
    }

    private VillagerDefendedArea own() {
        return new VillagerDefendedArea(new Location(this.world.world(), 0.5D, 64, 0.5D), 48.0D, 24.0D);
    }

    private VillagerDirtPitSites.Around around(final List<VillagerDefendedArea> others, final List<int[]> boxes, final Set<String> refused) {
        final List<VillagerDefendedArea> defended = new java.util.ArrayList<>(others);
        defended.add(this.own());
        return new VillagerDirtPitSites.Around(defended, boxes, List.of(), refused);
    }

    private VillagerDirtPitSites.Choice choose(final VillagerDirtPitSites.Around around) {
        return this.sites.choose(this.world.world(), 0, 0, 48.0D, Optional.empty(), around);
    }
}
