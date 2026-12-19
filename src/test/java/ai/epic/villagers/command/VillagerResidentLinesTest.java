package ai.epic.villagers.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerResidentLines}: a resident's line carries its body's entity
 * UUID, state, position, and label from Core, and a body Core does not know still gets a line.
 */
final class VillagerResidentLinesTest {
    @Test
    void joinsTheRosterRowWithCoresBodyAndLabel() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerResident baker = resident(4, "baker");
        final VillagerResident stranger = resident(8, "mason");
        final UUID entity = UUID.randomUUID();
        core.actors.register(VillagerCoreApiFixture.snapshot(
            baker.actorId(), baker.owner().ownerKey(), VillagerCoreApiFixture.position(208.25D, 70.0D, 160.5D), true, entity
        ));
        core.mannequins.labels.put(baker.owner().ownerKey(), new OverheadLabel("Ada\nBaker", OverheadLabel.Visibility.PUBLIC_EXCEPT, Set.of(UUID.randomUUID()), java.util.Optional.empty()));
        final VillagerResidentLines lines = new VillagerResidentLines(core.actors, core.mannequins);

        final String line = lines.line(baker);

        assertTrue(line.startsWith("- Resident4 role=baker gender=male schedule=standard bed="), line);
        assertTrue(line.endsWith(" entity=" + entity + " state=active at=minecraft:overworld 208.3 70.0 160.5"
            + " label=\"Ada/Baker\" visibility=PUBLIC_EXCEPT viewers=1"), line);
        core.mannequins.labels.clear();
        assertTrue(lines.line(baker).endsWith(" label=none"));
        assertEquals("- Resident8 role=mason gender=male schedule=standard bed=" + stranger.bedSlotKey()
            + " village=unknown actor=" + stranger.actorId() + " body=actor_not_found", lines.line(stranger));
        lines.villages(resident -> resident == baker ? "113:86:-294 (Pinehollow)" : "113:86:-294");
        assertTrue(lines.line(baker).contains(" bed=" + baker.bedSlotKey() + " village=113:86:-294 (Pinehollow) actor=" + baker.actorId()),
            lines.line(baker));
        assertTrue(lines.line(stranger).contains(" village=113:86:-294 actor="), "no brackets before a village is named");
    }

    private static VillagerResident resident(final int bedX, final String profession) {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            VillagerCoreApiFixture.position(0, 0, 0).worldId(), bedX, 64, 0, profession, "male"
        );
        return new VillagerResident(owner, UUID.randomUUID(), "Resident" + bedX, VillagerScheduleKind.STANDARD, 0L);
    }
}
