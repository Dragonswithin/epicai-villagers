package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPlayerGreetings} and the greeting rule of
 * {@link VillagerEngagementRegistry}: a player's use of a resident becomes a short Villagers-held
 * hold facing that player, attacks and residents on duty or asleep are not greeted, another
 * plugin's hold is never displaced and always replaces a greeting, and sociability scales a greeting
 * from none to twice its length.
 */
final class VillagerPlayerGreetingsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerPlayerGreetings greetings =
        new VillagerPlayerGreetings(this.baker.actorId()::equals, VillagerPlayerGreetings.DEFAULT_HOLD_TICKS, actorId -> this.sociability,actorId->this.trust);
    private double sociability = 0.5D;
    private double trust=0.5D;

    VillagerPlayerGreetingsTest() {
        this.core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.INTERACTION), this.greetings::onEvent);
    }

    @Test
    void greetsAPlayerWhoUsesAResidentAndRenewsOnTheNextUse() {
        final UUID player = UUID.randomUUID();
        this.use(player, CoreEventDetail.InteractionAction.ATTACK);
        assertEquals(0, this.greetings.tick(10L, VillagerResidentViews.capture(10L, this.baker), this.engagements, Set.of()));

        this.use(player, CoreEventDetail.InteractionAction.USE);
        assertEquals(1, this.greetings.tick(11L, VillagerResidentViews.capture(11L, this.baker), this.engagements, Set.of()));
        final VillagerEngagementStatus greeting = this.engagements.activeFor(this.baker.actorId()).orElseThrow();
        assertEquals(VillagerOwnership.PLUGIN_KEY, greeting.holder());
        assertEquals(VillagerPlayerGreetings.REASON, greeting.reasonCode());
        assertEquals(Optional.of(player), greeting.focusEntityId());
        assertEquals(11L + VillagerPlayerGreetings.DEFAULT_HOLD_TICKS, greeting.expiresTick());
        assertEquals(0, this.greetings.tick(12L, VillagerResidentViews.capture(12L, this.baker), this.engagements, Set.of()));

        this.use(player, CoreEventDetail.InteractionAction.USE);
        assertEquals(1, this.greetings.tick(50L, VillagerResidentViews.capture(50L, this.baker), this.engagements, Set.of()));
        final VillagerEngagementStatus renewed = this.engagements.activeFor(this.baker.actorId()).orElseThrow();
        assertEquals(greeting.engagementId(), renewed.engagementId());
        assertEquals(50L + VillagerPlayerGreetings.DEFAULT_HOLD_TICKS, renewed.expiresTick());
    }

    @Test
    void sociabilityScalesTheGreetingDownToNone() {
        this.sociability = 1.0D;
        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(1, this.greetings.tick(10L, VillagerResidentViews.capture(10L, this.baker), this.engagements, Set.of()));
        assertEquals(10L + 2L * VillagerPlayerGreetings.DEFAULT_HOLD_TICKS,
            this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());

        this.engagements.clear();
        this.sociability = 0.0D;
        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(0, this.greetings.tick(20L, VillagerResidentViews.capture(20L, this.baker), this.engagements, Set.of()));
    }

    @Test
    void leavesResidentsOnDutyAsleepOrFleeingAlone() {
        final VillagerResidentView sleeping = VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.SLEEPING, false);
        final VillagerResidentView onDuty = VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.ACTIVE, true);

        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(0, this.greetings.tick(10L, VillagerResidentViews.capture(10L, sleeping), this.engagements, Set.of()));
        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(0, this.greetings.tick(11L, VillagerResidentViews.capture(11L, onDuty), this.engagements, Set.of()));
        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(0, this.greetings.tick(
            12L, VillagerResidentViews.capture(12L, this.baker), this.engagements, Set.of(this.baker.actorId())
        ));
        assertTrue(this.engagements.activeActorIds().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new VillagerPlayerGreetings(actorId -> true, -1, actorId -> 0.5D,actorId->0.5D));
    }

    @Test
    void trustChangesOnlyProvenUnfamiliarGreetingsAndKeepsNeutralAndUnknownExact() {
        final UUID player=UUID.randomUUID();
        final var none=ai.epic.villagers.api.VillagerRelations.NONE;
        this.greetings.recognition((actor,other)->Optional.of(new VillagerPlayerRecognition.Fact(this.baker.resident().identityId(),false,true)));
        this.trust=0;
        this.greetings.relations(identity->none);
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(1,this.greetings.tick(10,VillagerResidentViews.capture(10,this.baker),this.engagements,Set.of()));
        assertEquals(110,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick(),"legacy UNKNOWN is not stranger");
        this.engagements.clear();
        this.greetings.relations(identity->none.withMetPlayers(Optional.of(Set.of(player))));
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(1,this.greetings.tick(20,VillagerResidentViews.capture(20,this.baker),this.engagements,Set.of()));
        assertEquals(120,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick(),"unnamed met UUID is familiar");
        this.engagements.clear();
        this.greetings.relations(identity->none.withMetPlayers(Optional.of(Set.of())));
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(0,this.greetings.tick(30,VillagerResidentViews.capture(30,this.baker),this.engagements,Set.of()));
        this.trust=.5;
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(1,this.greetings.tick(40,VillagerResidentViews.capture(40,this.baker),this.engagements,Set.of()));
        assertEquals(140,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());
        this.engagements.clear();this.trust=1;
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(1,this.greetings.tick(50,VillagerResidentViews.capture(50,this.baker),this.engagements,Set.of()));
        assertEquals(250,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());
    }

    @Test
    void lowTrustDoesNotEndAnOngoingTalkAndReplacementDoesNotInheritRecognition() {
        final UUID player=UUID.randomUUID();
        this.trust=0;
        this.greetings.recognition((actor,other)->Optional.of(new VillagerPlayerRecognition.Fact(this.baker.resident().identityId(),false,true)));
        this.greetings.relations(identity->identity.equals(this.baker.resident().identityId())
            ? ai.epic.villagers.api.VillagerRelations.NONE.withMetPlayers(Optional.of(Set.of())) : ai.epic.villagers.api.VillagerRelations.NONE);
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"),this.baker.actorId(),"dialogue",400),1);
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(0,this.greetings.tick(10,VillagerResidentViews.capture(10,this.baker),this.engagements,Set.of()));
        assertEquals(401,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());
        this.engagements.clear();
        final var replacement=VillagerResidentViews.view(this.world,4,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        this.use(player,CoreEventDetail.InteractionAction.USE);
        assertEquals(1,this.greetings.tick(20,VillagerResidentViews.capture(20,replacement),this.engagements,Set.of()));
        assertEquals(120,this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());
    }

    @Test
    void anotherPluginsHoldIsKeptAndReplacesAGreeting() {
        final PluginKey dialogue = new PluginKey("epicai-minds");
        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        this.greetings.tick(10L, VillagerResidentViews.capture(10L, this.baker), this.engagements, Set.of());
        final VillagerEngagementStatus greeting = this.engagements.activeFor(this.baker.actorId()).orElseThrow();

        final VillagerEngagementStatus conversation = this.engagements.engage(
            new VillagerEngagementRequest(dialogue, this.baker.actorId(), "dialogue", 400), 11L
        ).orElseThrow();
        assertEquals(dialogue, conversation.holder());
        assertEquals(VillagerEngagementState.RELEASED, this.engagements.status(greeting.engagementId()).orElseThrow().state());

        this.use(UUID.randomUUID(), CoreEventDetail.InteractionAction.USE);
        assertEquals(0, this.greetings.tick(12L, VillagerResidentViews.capture(12L, this.baker), this.engagements, Set.of()));
        assertEquals(dialogue, this.engagements.activeFor(this.baker.actorId()).orElseThrow().holder());
    }

    private void use(final UUID player, final CoreEventDetail.InteractionAction action) {
        this.core.events.publish(
            CoreEventKind.INTERACTION, this.baker.actorId(), player.toString(),
            action == CoreEventDetail.InteractionAction.USE ? "player_used" : "player_attacked",
            new CoreEventDetail.PlayerInteraction(player, action)
        );
    }
}
