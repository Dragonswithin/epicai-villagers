package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerSpeechService;
import ai.epic.villagers.service.DefaultVillagerSpeechService;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for a consumer's line over a resident's head, {@link DefaultVillagerSpeechService} over
 * {@link VillagerSpeech#relay} (kept in the runtime package for its resident-view fixtures): a
 * resident in an encounter, or under the caller's own hold, shows the line on its Core label hidden
 * from every online player outside the audience, turning nobody, until its ticks run out; a resident
 * not in talk, one calling a Villagers warning, and bad arguments are refused, as are calls off the
 * server thread or before the runtime runs.
 */
final class VillagerRelayedSpeechTest {
    private static final PluginKey MINDS = VillagerSpeechService.HOLDER;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = this.view(4);
    private final VillagerResidentView mason = this.view(6);
    private final VillagerResidentView farmer = this.view(30);
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerResidentEncounters encounters = new VillagerResidentEncounters(
        this.engagements, actorId -> 0.5D, view -> Optional.of(UUID.randomUUID()), (village, point) -> false, point -> false,
        () -> 0.0D, Logger.getLogger("test"));
    private final Map<ActorId,UUID> characters=new java.util.HashMap<>(Map.of(this.baker.actorId(),this.baker.resident().identityId(),
        this.mason.actorId(),this.mason.resident().identityId(),this.farmer.actorId(),this.farmer.resident().identityId()));
    private java.time.Instant now=java.time.Instant.parse("2026-11-17T20:00:00Z");
    private final VillagerSpeech speech = new VillagerSpeech(this.core.mannequins, this.core.control,this.core.actors,actor->Optional.ofNullable(this.characters.get(actor)), ()->this.now);
    private final UUID listener = UUID.randomUUID();
    private final UUID passerby = UUID.randomUUID();
    private final UUID farAway = UUID.randomUUID();
    private long tick = 100L;
    private boolean serverThread = true;
    private boolean running = true;
    private final DefaultVillagerSpeechService service = new DefaultVillagerSpeechService(
        this.engagements,
        () -> this.running ? Optional.of(this.encounters) : Optional.empty(),
        () -> this.running ? Optional.of(this.speech) : Optional.empty(),
        () -> this.tick,
        () -> this.serverThread
    );

    VillagerRelayedSpeechTest() {
        this.core.mannequins.labelClock=()->this.now;
        this.core.actors.register(this.baker.snapshot());
        this.core.actors.register(this.mason.snapshot());
        this.core.actors.register(this.farmer.snapshot());
        this.encounters.tick(this.tick, VillagerResidentViews.capture(this.tick, this.baker, this.mason, this.farmer),
            Set.of(), Set.of(), Map.of());
    }

    @Test
    void aResidentInAnEncounterShowsTheLineOnlyToItsAudienceUntilItsTicksRunOut() {
        final ApiResult<Long> said = this.service.say(MINDS, this.baker.actorId(), "  Fresh\n bread   today. ", 60, Set.of(this.listener));
        assertEquals(Optional.of(160L), said.value());
        final OverheadLabel label = this.label(this.baker);
        assertEquals("Fresh bread today.", label.text());
        assertEquals(OverheadLabel.Visibility.CAPTURED_ONLY,label.visibility());
        assertEquals(Set.of(this.listener), label.viewers());
        assertEquals(Optional.of(this.now.plusSeconds(3)),label.expiresAt());
        assertFalse(this.core.control.looks.containsKey(this.baker.actorId()));
        assertTrue(this.speech.speaking().contains(this.baker.actorId()));

        assertEquals(Optional.of(140L), this.service.say(MINDS, this.baker.actorId(), "Mind the oven.", 40, Set.of(this.listener)).value());
        assertEquals("Mind the oven.", this.label(this.baker).text());
        assertTrue(this.speech.tick(139L).isEmpty());
        assertEquals(Set.of(this.baker.actorId()), this.speech.tick(140L));
    }

    @Test
    void aResidentOutsideAnyTalkIsRefusedUntilTheCallerHoldsIt() {
        assertEquals("resident_not_in_talk", this.say(this.farmer.actorId()).code());
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-guilds"), this.farmer.actorId(), "talk", 400), 100L);
        assertEquals(ApiOutcome.CONFLICT, this.say(this.farmer.actorId()).outcome());
        this.engagements.clear();
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.farmer.actorId(), "talk", 400), 100L);
        assertTrue(this.say(this.farmer.actorId()).succeeded());

        final ActorId bodiless = new ActorId(UUID.randomUUID());
        this.engagements.engage(new VillagerEngagementRequest(MINDS, bodiless, "talk", 400), 100L);
        assertEquals("label_unavailable", this.say(bodiless).code());
    }

    @Test
    void expirationClearsTheCoreLabelBeforeForgettingTheEphemeralLine() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(160L));
        assertFalse(this.core.mannequins.labels.containsKey(this.baker.snapshot().ownerKey()),
            "expired speech cannot remain stored until a later name-sync pass");
        assertTrue(this.speech.speaking().isEmpty());
    }

    @Test
    void stopClearsTheCoreLabelInsteadOfLeavingPrivateTextForRestore() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.speech.stop();
        assertFalse(this.core.mannequins.labels.containsKey(this.baker.snapshot().ownerKey()),
            "shutdown must not leave an ephemeral consumer line as the stored Core label");
        assertTrue(this.speech.speaking().isEmpty());
    }

    @Test
    void failedClearRetainsItsIdentityAndStopMakesOnlyOneBoundedAttempt() {
        assertTrue(this.say(this.baker.actorId()).succeeded());final var original=this.label(this.baker);
        this.core.mannequins.labelClearRefusal=ApiResult.failure(ApiOutcome.UNAVAILABLE,"label_unavailable","fixture");
        assertTrue(this.speech.tick(160L).isEmpty());assertEquals(Set.of(this.baker.actorId()),this.speech.speaking());
        assertEquals(original,this.label(this.baker));
        assertEquals(Set.of(this.baker.actorId()),this.speech.stop());assertEquals(2,this.core.mannequins.labelClearAttempts.size());
        this.core.mannequins.labelClearRefusal=null;
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(161L));assertTrue(this.speech.speaking().isEmpty());
        assertEquals(3,this.core.mannequins.labelClearAttempts.size());
    }

    @Test
    void unknownLabelReadNeverBecomesAnEmptyOrClearedLabel() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.core.mannequins.labelReadRefusal=ApiResult.failure(ApiOutcome.UNAVAILABLE,"label_unavailable","fixture");
        assertTrue(this.speech.tick(160L).isEmpty());assertEquals(Set.of(this.baker.actorId()),this.speech.speaking());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        this.core.mannequins.labelReadRefusal=null;
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(161L));
    }

    @Test
    void cleanupNeverClearsANewerWarningOrAnExternallyReplacedNameLabel() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        final var replacement=OverheadLabel.forAll("Current public name");
        this.core.mannequins.labels.put(this.baker.snapshot().ownerKey(),replacement);
        assertTrue(this.speech.tick(160L).isEmpty(),"a superseding label must not trigger name-sync invalidation");
        assertEquals(replacement,this.label(this.baker));assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.core.mannequins.onLabelRead=owner->{
            this.core.mannequins.onLabelRead=ignored->{ };
            assertTrue(this.speech.say(this.baker.actorId(),"Guard warning",this.listener,160L));
        };
        assertTrue(this.speech.tick(160L).isEmpty());assertEquals("Guard warning",this.label(this.baker).text());
        assertTrue(this.speech.warning(this.baker.actorId()));assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
    }

    @Test
    void replacementCharacterOrBodyCannotInheritOldCleanupAuthority() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.characters.put(this.baker.actorId(),UUID.randomUUID());
        assertTrue(this.speech.stop().isEmpty());assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertTrue(this.core.mannequins.labels.containsKey(this.baker.snapshot().ownerKey()));
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.core.actors.register(VillagerCoreApiFixture.snapshot(this.baker.actorId(),this.baker.snapshot().ownerKey(),
            this.baker.snapshot().position().orElseThrow(),true,UUID.randomUUID()));
        assertTrue(this.speech.stop().isEmpty());assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertTrue(this.core.mannequins.labels.containsKey(this.baker.snapshot().ownerKey()));
    }

    @Test
    void aNewerIdenticalRelayPublishedDuringTheReadKeepsItsOwnLifetime() {
        assertTrue(this.say(this.baker.actorId()).succeeded());final var original=this.label(this.baker);
        this.core.mannequins.onLabelRead=owner->{
            this.core.mannequins.onLabelRead=ignored->{ };this.tick=160L;
            assertTrue(this.say(this.baker.actorId()).succeeded());
        };
        assertTrue(this.speech.tick(160L).isEmpty());assertEquals(original,this.label(this.baker));
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());assertTrue(this.speech.speaking().contains(this.baker.actorId()));
        assertTrue(this.speech.tick(219L).isEmpty());
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(220L));
    }

    @Test
    void missingCharacterEvidenceRetainsUncertaintyWithoutTouchingCurrentPresentation() {
        assertTrue(this.say(this.baker.actorId()).succeeded());this.characters.remove(this.baker.actorId());
        assertEquals(Set.of(this.baker.actorId()),this.speech.stop());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());assertTrue(this.speech.speaking().contains(this.baker.actorId()));
    }

    @Test
    void aVillagersWarningIsNeverCovered() {
        assertTrue(this.speech.say(this.mason.actorId(), "Help! Guards!", this.listener, this.tick));
        assertEquals("villagers_line_showing", this.say(this.mason.actorId()).code());
        assertEquals("Help! Guards!", this.label(this.mason).text());
    }

    @Test
    void badArgumentsTheWrongHolderTheWrongThreadAndAStoppedRuntimeAreRefused() {
        final ActorId actorId = this.baker.actorId();
        assertEquals("speech_arguments_required", this.service.say(MINDS, actorId, null, 60, Set.of(this.listener)).code());
        assertEquals(ApiOutcome.UNAUTHORIZED, this.service.say(new PluginKey("other-plugin"), actorId, "Hello.", 60, Set.of(this.listener)).outcome());
        assertEquals("text_out_of_range", this.service.say(MINDS, actorId, " \n ", 60, Set.of(this.listener)).code());
        assertEquals("text_out_of_range",
            this.service.say(MINDS, actorId, "a".repeat(VillagerSpeechService.MAX_TEXT_LENGTH + 1), 60, Set.of(this.listener)).code());
        assertTrue(this.service.say(MINDS, actorId, "a".repeat(VillagerSpeechService.MAX_TEXT_LENGTH), 60, Set.of(this.listener)).succeeded());
        assertEquals("duration_out_of_range", this.service.say(MINDS, actorId, "Hello.", VillagerSpeechService.MIN_TICKS - 1, Set.of(this.listener)).code());
        assertEquals("duration_out_of_range", this.service.say(MINDS, actorId, "Hello.", VillagerSpeechService.MAX_TICKS + 1, Set.of(this.listener)).code());
        assertEquals("audience_required", this.service.say(MINDS, actorId, "Hello.", 60, Set.of()).code());
        this.running = false;
        assertEquals("villagers_runtime_not_started", this.say(actorId).code());
        this.serverThread = false;
        assertEquals("server_thread_required", this.say(actorId).code());
    }

    @Test
    void originalCapturedAudienceIsImmutableAndOfflineRecipientsAreNotDiscarded() {
        final UUID originallyOffline=UUID.randomUUID();
        final var audience=new java.util.HashSet<>(Set.of(this.listener,originallyOffline));
        assertTrue(this.service.say(MINDS,this.baker.actorId(),"Captured words",60,audience).succeeded());
        audience.add(this.passerby);
        final var published=this.label(this.baker);
        assertEquals(OverheadLabel.Visibility.CAPTURED_ONLY,published.visibility());
        assertEquals(Set.of(this.listener,originallyOffline),published.viewers());
        assertFalse(published.viewers().contains(this.passerby));
        assertFalse(published.viewers().contains(UUID.randomUUID()),"uncaptured new/reconnecting UUID cannot join the policy");
        assertTrue(published.viewers().contains(this.listener),"a captured UUID remains the same identity on reconnect");
    }

    @Test
    void utcExpiryIsNotRenewedByReadsAndEndsEvenIfPolicyTickDoesNotAdvance() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        final var deadline=this.label(this.baker).expiresAt().orElseThrow();
        this.now=this.now.plusSeconds(2);
        assertEquals(Optional.of(deadline),this.core.mannequins.label(this.baker.actorId()).value().orElseThrow()
            .label().orElseThrow().expiresAt());
        assertTrue(this.speech.tick(100L).isEmpty());
        this.now=deadline;
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(100L));
        assertTrue(this.core.mannequins.label(this.baker.actorId()).value().orElseThrow().label().isEmpty());
    }

    @Test
    void anIdenticalForeignOrNewerSameWriterPublicationIsNeverValueCleared() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.replace(new PluginKey("another-authorized-owner"),this.label(this.baker));
        assertTrue(this.speech.tick(160L).isEmpty());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertTrue(this.label(this.baker)!=null);
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.replace(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,this.label(this.baker));
        assertTrue(this.speech.tick(160L).isEmpty());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertTrue(this.label(this.baker)!=null);
    }

    @Test
    void aRevisionChangeAfterReadRefusesCasAndPreservesTheNewWarning() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        this.core.mannequins.onLabelWrite=update->{
            if(update.label().isEmpty()) {
                this.core.mannequins.onLabelWrite=ignored->{ };
                this.replace(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,OverheadLabel.forAll("New warning"));
            }
        };
        assertTrue(this.speech.tick(160L).isEmpty());
        assertEquals("New warning",this.label(this.baker).text());
        assertTrue(this.speech.speaking().contains(this.baker.actorId()),"refused CAS retains uncertainty until next exact read");
        assertTrue(this.speech.tick(161L).isEmpty());
        assertFalse(this.speech.speaking().contains(this.baker.actorId()));
        assertEquals("New warning",this.label(this.baker).text());
    }

    @Test
    void aLostPublicationReplyNeverGuessesItsRevisionOrFallsBackToPublic() {
        this.core.mannequins.labelReply=publication->ApiResult.failure(ApiOutcome.UNAVAILABLE,"reply_lost","fixture");
        assertEquals("label_unavailable",this.say(this.baker.actorId()).code());
        assertEquals(OverheadLabel.Visibility.CAPTURED_ONLY,this.label(this.baker).visibility());
        assertTrue(this.speech.tick(160L).isEmpty());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
        assertEquals(Set.of(this.baker.actorId()),this.speech.speaking());
        this.now=this.now.plusSeconds(3);
        assertEquals(Set.of(this.baker.actorId()),this.speech.tick(160L));
    }

    @Test
    void changedWorldCannotInheritOldCleanupAuthority() {
        assertTrue(this.say(this.baker.actorId()).succeeded());
        final var before=this.baker.snapshot();final var p=before.position().orElseThrow();
        this.core.actors.register(VillagerCoreApiFixture.snapshot(before.actorId(),before.ownerKey(),
            new ai.epic.core.api.WorldPosition(UUID.randomUUID(),p.worldKey(),p.x(),p.y(),p.z(),0,0),true,
            UUID.fromString(before.providerKey().value())));
        assertTrue(this.speech.stop().isEmpty());
        assertTrue(this.core.mannequins.labelClearAttempts.isEmpty());
    }

    @Test
    void oversizedOrMissingAudienceIdentityIsATypedRefusal() {
        final var many=new java.util.HashSet<UUID>();
        for(int i=0;i<1025;i++){many.add(UUID.randomUUID());}
        assertEquals("audience_out_of_range",this.service.say(MINDS,this.baker.actorId(),"Hello",60,many).code());
        many.clear();many.add(null);
        assertEquals("audience_out_of_range",this.service.say(MINDS,this.baker.actorId(),"Hello",60,many).code());
    }

    private void replace(final PluginKey writer,final OverheadLabel label) {
        final var body=this.baker.snapshot();
        assertTrue(this.core.mannequins.setLabel(writer,new ai.epic.core.api.mannequin.LabelUpdate(body.actorId(),
            UUID.fromString(body.providerKey().value()),body.position().orElseThrow().worldId(),Optional.empty(),Optional.of(label))).succeeded());
    }

    private ApiResult<Long> say(final ActorId actorId) {
        return this.service.say(MINDS, actorId, "Good day.", 60, Set.of(this.listener));
    }

    private OverheadLabel label(final VillagerResidentView view) {
        return this.core.mannequins.labels.get(view.resident().owner().ownerKey());
    }

    private VillagerResidentView view(final int bedX) {
        return VillagerResidentViews.view(this.world, bedX, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }
}
