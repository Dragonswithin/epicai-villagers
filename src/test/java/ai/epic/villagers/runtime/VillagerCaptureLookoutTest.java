package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.defence.VillagerResidentLookout;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCaptureLookout} and {@link VillagerSpeech}: residents are found
 * by entity, a block belongs to the nearest bed's home within reach, only an awake resident
 * whose scene holds the player witnesses, a spoken line shows on the label, reaches the
 * listener's chat under the speaker's name, turns the speaker toward the player, and ends after
 * its time, and a reported hostile player becomes a threat.
 */
final class VillagerCaptureLookoutTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
    );
    private final VillagerResidentView sleeper = VillagerResidentViews.view(
        this.world, 6, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
    );
    private final AtomicLong tick = new AtomicLong(1L);
    private final List<String> chat = new ArrayList<>();
    private final VillagerSpeech speech = new VillagerSpeech(this.core.mannequins, this.core.control,this.core.actors,
        actor->List.of(this.baker,this.guard,this.sleeper).stream().filter(view->view.actorId().equals(actor))
            .map(view->view.resident().identityId()).findFirst(), java.time.Instant::now);
    private final VillagerThreatWatch watch = new VillagerThreatWatch(this.core.perception, (player, village) -> true);
    private final VillagerWarningPresentations warnings = new VillagerWarningPresentations(
        actor->List.of(this.baker,this.guard,this.sleeper).stream().filter(view->view.actorId().equals(actor)).map(view->
            new ai.epic.villagers.api.VillagerResidentProfile(view.resident().identityId(),view.resident().identityName(),
                view.actorId(),view.resident().owner().ownerKey(),view.resident().bedSlotKey(),view.professionId(),
                "Resident role", "male",view.resident().scheduleKind(),view.villageKey(),0L)).findFirst(),
        player->true,()->true);
    private final VillagerCaptureLookout lookout = new VillagerCaptureLookout(
        () -> VillagerResidentViews.capture(1L, this.baker, this.guard, this.sleeper),
        this.core.perception, this.speech, this.watch, this.tick::get,
        (player, message) -> this.chat.add(player + " " + message), this.warnings
    );

    @Test
    void findsResidentsHomesAndWitnesses() {
        final UUID bakerEntity = VillagerResidentDirectory.providerEntityId(this.baker.snapshot()).orElseThrow();
        assertEquals(Optional.of(resident(this.baker)), this.lookout.byEntity(bakerEntity));
        assertTrue(this.lookout.byEntity(UUID.randomUUID()).isEmpty());

        assertEquals(Optional.of(resident(this.baker)), this.lookout.homeOwner(this.world.location(3.0D, 65.0D, 2.0D)));
        assertEquals(Optional.of(resident(this.guard)), this.lookout.homeOwner(this.world.location(12.0D, 64.0D, 0.0D)));
        assertTrue(this.lookout.homeOwner(this.world.location(30.0D, 64.0D, 0.0D)).isEmpty());
        assertTrue(this.lookout.homeOwner(this.world.location(4.0D, 70.0D, 0.0D)).isEmpty());

        final UUID player = UUID.randomUUID();
        this.core.perception.scenes.put(this.baker.actorId(), List.of());
        this.core.perception.scenes.put(this.sleeper.actorId(), List.of(FakePerception.entity(player, "minecraft:player", false, 6.0D, 0.0D)));
        this.core.perception.scenes.put(this.guard.actorId(), List.of(FakePerception.entity(player, "minecraft:player", false, 6.0D, 0.0D)));
        assertEquals(Optional.of(resident(this.guard)), this.lookout.witness(player, this.world.location(6.0D, 64.0D, 0.0D)));
        assertEquals(List.of(this.baker.actorId(), this.guard.actorId()), this.core.perception.sceneReads);
        assertTrue(this.lookout.witness(player, this.world.location(60.0D, 64.0D, 0.0D)).isEmpty());
    }

    @Test
    void aSpokenLineShowsTurnsTheSpeakerAndEnds() {
        this.core.actors.register(this.baker.snapshot());
        final UUID player = UUID.randomUUID();

        this.lookout.say(this.baker.actorId(), "Hey! Stay out of my chest!", player);
        final var label=this.core.mannequins.labels.get(this.baker.resident().owner().ownerKey());
        assertEquals("Hey! Stay out of my chest!",label.text());
        assertEquals(OverheadLabel.Visibility.PUBLIC_EXCEPT,label.visibility());
        assertTrue(label.expiresAt().isPresent());
        assertEquals(List.of(player + " <Resident4> Hey! Stay out of my chest!"), this.chat);
        assertEquals(Optional.of(player), this.core.control.looks.get(this.baker.actorId()).entityId());
        assertEquals(Set.of(this.baker.actorId()), this.speech.speaking());

        assertTrue(this.speech.tick(VillagerSpeech.SPEECH_TICKS).isEmpty());
        assertEquals(Set.of(this.baker.actorId()), this.speech.tick(1L + VillagerSpeech.SPEECH_TICKS));
        assertTrue(this.speech.speaking().isEmpty());
        assertTrue(this.core.control.looks.isEmpty());
    }

    @Test
    void aLineReachesChatEvenWhenTheSpeakerIsNotInTheCapture() {
        final UUID player = UUID.randomUUID();
        final ai.epic.core.api.actor.ActorId stranger = ai.epic.core.api.actor.ActorId.random();

        this.lookout.say(stranger, "Guards! Help!", player);

        assertEquals(List.of(player + " <" + VillagerCaptureLookout.UNNAMED_SPEAKER + "> Guards! Help!"), this.chat);
    }

    @Test
    void aReportedPlayerBecomesAThreatTheGuardsAnswer() {
        final UUID player = UUID.randomUUID();
        this.lookout.report(player, "village-a", this.world.location(6.0D, 64.0D, 0.0D));
        assertEquals(
            List.of(player),
            this.watch.threats("village-a", this.baker.villageCenter()).stream()
                .map(VillagerDefenceAllocator.Threat::entityId).toList()
        );
    }

    @Test
    void anAcknowledgedStyledPrivateWarningReplacesOnlyTheChatFallback() {
        this.core.actors.register(this.baker.snapshot());final UUID player=UUID.randomUUID();
        assertTrue(this.warnings.register(ai.epic.villagers.api.VillagerWarningService.HOLDER,(warning,delivery)->{
            assertEquals(this.baker.resident().identityId(),warning.speaker().identityId());
            assertEquals(player,warning.listenerId());
            this.chat.add(player+" styled "+warning.speaker().identityName()+": "+warning.text());
            assertTrue(delivery.delivered());assertFalse(delivery.delivered());
        }).succeeded());
        this.lookout.say(this.baker.actorId(),"Hey! That's not your house!",player);
        assertEquals(List.of(player+" styled Resident4: Hey! That's not your house!"),this.chat);
        assertEquals("Hey! That's not your house!",this.core.mannequins.labels.get(this.baker.snapshot().ownerKey()).text(),
            "the optional presenter never owns or suppresses the existing overhead warning");
    }

    @Test
    void anOptionalPresenterFailureFallsBackOnceUnlessItAlreadyDelivered() {
        final UUID player=UUID.randomUUID();
        final var first=this.warnings.register(ai.epic.villagers.api.VillagerWarningService.HOLDER,
            (warning,delivery)->{throw new IllegalStateException("formatter refused before send");}).value().orElseThrow();
        this.lookout.say(this.baker.actorId(),"Keep out!",player);
        assertEquals(List.of(player+" <Resident4> Keep out!"),this.chat);
        first.close();this.chat.clear();
        this.warnings.register(ai.epic.villagers.api.VillagerWarningService.HOLDER,(warning,delivery)->{
            this.chat.add(player+" actual immediate send");assertTrue(delivery.delivered());
            throw new IllegalStateException("formatter failed after acknowledged send");
        });
        this.lookout.say(this.baker.actorId(),"Keep out!",player);
        assertEquals(List.of(player+" actual immediate send"),this.chat,"no duplicate standalone fallback");
    }

    private static VillagerResidentLookout.Resident resident(final VillagerResidentView view) {
        return new VillagerResidentLookout.Resident(view.actorId(), view.villageKey());
    }
}
