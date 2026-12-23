package ai.epic.villagers.defence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for what {@link VillagerVillageDefence} tells an operator and the AI tools of a player: what stands against
 * them by village, without what has run out by that village's world and with what cannot be judged because its world is not
 * loaded; whether the file still holds it after a pardon; and how {@link VillagerKnownPlayers} finds and names them. The
 * offences themselves are tested in {@link VillagerHostilityLedgerTest}.
 */
final class VillagerVillageDefenceTest {
    private static final UUID STEVE = UUID.randomUUID();
    private static final UUID ALEX = UUID.randomUUID();
    private static final Map<String, UUID> CACHED = Map.of("Steve", STEVE);

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerHostilityLedger ledger = new VillagerHostilityLedger();
    private final Function<UUID, World> worlds = id -> id.equals(this.world.worldId()) ? this.world.world() : null;
    private VillagerHostilityStore store;
    private VillagerVillageDefence defence;

    @BeforeEach
    void create(@TempDir final Path folder) {
        this.store = new VillagerHostilityStore(folder.resolve(VillagerHostilityStore.FILE_NAME));
        this.defence = new VillagerVillageDefence(this.ledger, this.store, new VillagerKnownPlayers(
            name -> Optional.ofNullable(CACHED.get(name)), id -> id.equals(STEVE) ? Optional.of("Steve") : Optional.empty()), Logger.getLogger("test"));
    }

    @Test
    void whatHasRunOutDoesNotStandAndAWorldThatIsNotLoadedCounts() {
        final String near = this.world.worldId() + ":0:64:0";
        final String next = this.world.worldId() + ":9:64:0";
        final String elsewhere = UUID.randomUUID() + ":0:64:0";
        this.ledger.trespass(STEVE, near, 0L);
        this.ledger.strike(STEVE, next, 3.0D, true, 0L);
        this.ledger.trespass(STEVE, elsewhere, 0L);
        this.ledger.trespass(STEVE, "no-village-key", 0L);
        this.ledger.trespass(ALEX, near, 0L);

        this.world.time(VillagerHostilityLedger.WARNING_TICKS - 1L);
        assertEquals(List.of(near, next, elsewhere, "no-village-key").stream().sorted().toList(),
            List.copyOf(this.defence.held(STEVE, this.worlds).keySet()));
        this.world.time(VillagerHostilityLedger.WARNING_TICKS);
        assertEquals(List.of(next, elsewhere, "no-village-key").stream().sorted().toList(),
            List.copyOf(this.defence.held(STEVE, this.worlds).keySet()), "the warning ran out");
        assertTrue(this.defence.held(STEVE, this.worlds).get(next).hostileUntil().isPresent());
        assertEquals(5, this.defence.standings().size(), "looking changes nothing");
        assertTrue(this.defence.held(UUID.randomUUID(), this.worlds).isEmpty());
    }

    @Test
    void theFileSaysWhetherAPardonLasts() throws Exception {
        this.ledger.trespass(STEVE, "north", 0L);
        this.ledger.trespass(ALEX, "north", 0L);
        this.store.save(this.ledger);
        assertTrue(this.defence.saved(STEVE));

        assertTrue(this.defence.pardon(STEVE));

        assertFalse(this.defence.saved(STEVE));
        assertTrue(this.defence.saved(ALEX));
        assertFalse(this.defence.pardon(STEVE));
    }

    @Test
    void aPlayerIsFoundByACachedNameOrByIdAndNamedByIdWhenNoNameIsKnown() {
        assertEquals(Optional.of(STEVE), this.defence.players().find("Steve"));
        assertEquals(Optional.empty(), this.defence.players().find("Alex"));
        assertEquals(Optional.of(ALEX), this.defence.players().find(ALEX.toString()));
        assertEquals("Steve", this.defence.players().name(STEVE));
        assertEquals(ALEX.toString(), this.defence.players().name(ALEX));
    }
}
