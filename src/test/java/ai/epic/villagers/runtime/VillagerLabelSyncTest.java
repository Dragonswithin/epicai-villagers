package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerSkinCatalog;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerLabelSync}: per-player labels carry the name and profession and
 * hide from players who opted out, a preference change rewrites them, an unchanged label is not
 * sent again until {@link VillagerLabelSync#refresh}, and with per-player labels off a label an
 * earlier run left is cleared once.
 */
final class VillagerLabelSyncTest {
    @Test
    void labelsEveryResidentAndHidesThemFromPlayersWhoOptedOut(@TempDir final Path directory) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.actors.register(baker.snapshot());
        final VillagerLabelPreferences preferences = VillagerLabelPreferences.load(directory.resolve("labels.yml"));
        final VillagerLabelSync sync = new VillagerLabelSync(
            core.mannequins, new VillagerResidentPresentation(VillagerSkinCatalog.empty(), true), preferences
        );

        assertEquals(2, sync.tick(VillagerResidentViews.capture(1L, baker), Set.of()));
        final OverheadLabel label = core.mannequins.labels.get(baker.resident().owner().ownerKey());
        assertEquals("Resident4\nBaker", label.text());
        assertTrue(label.viewers().isEmpty());
        assertEquals(0, sync.tick(VillagerResidentViews.capture(2L, baker), Set.of()));

        final UUID player = UUID.randomUUID();
        assertTrue(preferences.setVisible(player, false));
        assertEquals(2, sync.tick(VillagerResidentViews.capture(3L, baker), Set.of()));
        assertEquals(Set.of(player), core.mannequins.labels.get(baker.resident().owner().ownerKey()).viewers());
        assertEquals(Set.of(player), VillagerLabelPreferences.load(directory.resolve("labels.yml")).hidden());

        core.mannequins.labels.remove(baker.resident().owner().ownerKey());
        assertEquals(0, sync.tick(VillagerResidentViews.capture(4L, baker), Set.of()));
        sync.refresh();
        assertEquals(2, sync.tick(VillagerResidentViews.capture(5L, baker), Set.of()));
        assertEquals(Set.of(player), core.mannequins.labels.get(baker.resident().owner().ownerKey()).viewers());
    }

    @Test
    void clearsALabelAnEarlierRunLeftWhenPerPlayerLabelsAreOff(@TempDir final Path directory) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.actors.register(baker.snapshot());
        core.mannequins.labels.put(baker.resident().owner().ownerKey(), OverheadLabel.forAll("Old"));
        final VillagerLabelSync sync = new VillagerLabelSync(
            core.mannequins, new VillagerResidentPresentation(VillagerSkinCatalog.empty()),
            VillagerLabelPreferences.load(directory.resolve("labels.yml"))
        );

        assertEquals(2, sync.tick(VillagerResidentViews.capture(1L, baker), Set.of()));
        assertFalse(core.mannequins.labels.containsKey(baker.resident().owner().ownerKey()));
        assertEquals(0, sync.tick(VillagerResidentViews.capture(2L, baker), Set.of()));
    }
    @Test
    void restoredCapturedSpeechWaitsForCoreExpiryBeforeANameCanReplaceIt(@TempDir final Path directory) throws Exception {
        final var core=new VillagerCoreApiFixture();final var world=new VillagerWorldFixture();
        final var resident=VillagerResidentViews.view(world,4,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        core.actors.register(resident.snapshot());
        final java.time.Instant[] now={java.time.Instant.parse("2026-11-17T20:00:00Z")};
        core.mannequins.labelClock=()->now[0];
        final var captured=OverheadLabel.captured("Private persisted words",Set.of(UUID.randomUUID()),now[0].plusSeconds(3));
        core.mannequins.labels.put(resident.resident().owner().ownerKey(),captured);
        final var sync=new VillagerLabelSync(core.mannequins,new VillagerResidentPresentation(VillagerSkinCatalog.empty(),true),
            VillagerLabelPreferences.load(directory.resolve("labels.yml")));
        assertEquals(1,sync.tick(VillagerResidentViews.capture(1,resident),Set.of()));
        assertEquals(captured,core.mannequins.labels.get(resident.resident().owner().ownerKey()));
        assertTrue(core.mannequins.labelUpdates.isEmpty(),"no restart public fallback for a live captured line");
        now[0]=now[0].plusSeconds(3);
        assertEquals(2,sync.tick(VillagerResidentViews.capture(2,resident),Set.of()));
        final var name=core.mannequins.labels.get(resident.resident().owner().ownerKey());
        assertEquals(OverheadLabel.Visibility.PUBLIC_EXCEPT,name.visibility());
        assertEquals("Resident4\nBaker",name.text());assertTrue(name.expiresAt().isEmpty());
    }

    @Test
    void nameSyncLeavesAForeignPublicationAlone(@TempDir final Path directory) throws Exception {
        final var core=new VillagerCoreApiFixture();final var world=new VillagerWorldFixture();
        final var resident=VillagerResidentViews.view(world,4,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        core.actors.register(resident.snapshot());final var body=resident.snapshot();
        final var foreign=OverheadLabel.forAll("Foreign owned label");
        assertTrue(core.mannequins.setLabel(new ai.epic.core.api.PluginKey("another-authorized-owner"),
            new ai.epic.core.api.mannequin.LabelUpdate(body.actorId(),UUID.fromString(body.providerKey().value()),
                body.position().orElseThrow().worldId(),java.util.Optional.empty(),java.util.Optional.of(foreign))).succeeded());
        final var sync=new VillagerLabelSync(core.mannequins,new VillagerResidentPresentation(VillagerSkinCatalog.empty(),true),
            VillagerLabelPreferences.load(directory.resolve("labels.yml")));
        assertEquals(1,sync.tick(VillagerResidentViews.capture(1,resident),Set.of()));
        assertEquals(foreign,core.mannequins.labels.get(resident.resident().owner().ownerKey()));
        assertEquals(1,core.mannequins.labelUpdates.size(),"only the fixture's foreign publication was written");
    }

}
