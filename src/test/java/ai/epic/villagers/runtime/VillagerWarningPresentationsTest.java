package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.api.*;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Exact-recipient identity, optional integration failures and registration/receipt lifetime. */
final class VillagerWarningPresentationsTest {
    private static final ActorId ACTOR=ActorId.random();
    private static final UUID CHARACTER=UUID.randomUUID();
    private static final UUID PLAYER=UUID.randomUUID();
    private boolean thread=true;
    private boolean online=true;
    private VillagerResidentProfile profile=profile(CHARACTER);
    private final VillagerWarningPresentations service=new VillagerWarningPresentations(
        actor->actor.equals(ACTOR)?Optional.ofNullable(this.profile):Optional.empty(),
        player->this.online && player.equals(PLAYER),()->this.thread);

    @Test
    void standaloneAbsenceAndExplicitDeclineRemainFallback() {
        assertFalse(this.present());
        assertTrue(this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{ }).succeeded());
        assertFalse(this.present());
    }

    @Test
    void exactCurrentIdentityRecipientAndLiteralArePassedWithoutAPlayerNameOrPermissionGate() {
        this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{
            assertEquals(this.profile,warning.speaker());assertEquals(PLAYER,warning.listenerId());
            assertEquals("Hey! That's not your house!",warning.text());assertTrue(receipt.delivered());
        });
        assertTrue(this.present());
    }

    @Test
    void onlyOneOwnedRegistrationIsActiveAndOldCloseCannotRemoveANewerOne() {
        final var old=this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->receipt.delivered()).value().orElseThrow();
        assertEquals("warning_presenter_registered",this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{ }).code());
        assertTrue(this.present());old.close();old.close();assertFalse(this.present());
        final var next=this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->receipt.delivered()).value().orElseThrow();
        assertNotEquals(old.id(),next.id());old.close();assertTrue(this.present());
        next.close();assertFalse(this.present());
    }

    @Test
    void lateQueuedOrOffThreadAcknowledgementIsNotDelivery() {
        final VillagerWarningDelivery[] retained={null};
        this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{
            retained[0]=receipt;this.thread=false;assertFalse(receipt.delivered());this.thread=true;
        });
        assertFalse(this.present());assertFalse(retained[0].delivered());
    }

    @Test
    void missingReplacedOfflineAndOffThreadContextNeverCallsThePresenter() {
        final int[] calls={0};
        this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{calls[0]++;receipt.delivered();});
        this.online=false;assertFalse(this.present());this.online=true;
        this.profile=profile(UUID.randomUUID());assertFalse(this.present());
        this.profile=null;assertFalse(this.present());this.profile=profile(CHARACTER);
        assertFalse(this.service.present(ACTOR,Optional.empty(),PLAYER,"Warning"));
        this.thread=false;assertFalse(this.present());this.thread=true;
        assertEquals(0,calls[0]);assertTrue(this.present());assertEquals(1,calls[0]);
    }

    @Test
    void refusalExceptionAndLinkageFailureCannotDisableTheStandaloneFallback() {
        final var first=this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{throw new RuntimeException("formatter");})
            .value().orElseThrow();
        assertFalse(this.present());first.close();
        this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{throw new NoClassDefFoundError("optional presenter");});
        assertFalse(this.present());
    }

    @Test
    void shutdownClearsRegistrationAndAnOldServiceHandleCannotReopenIt() {
        final var owned=this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->receipt.delivered()).value().orElseThrow();
        this.service.stop();assertFalse(this.present());owned.close();
        assertEquals("warning_presenter_stopped",this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{ }).code());
    }

    @Test
    void consumerDisableWithdrawsTheOldCallbackButAllowsAFreshEnable() {
        final var old=this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->receipt.delivered()).value().orElseThrow();
        this.service.consumerStopped();assertFalse(this.present());
        this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->receipt.delivered());
        old.close();assertTrue(this.present());
    }

    @Test
    void registrationValidatesThreadHolderAndArguments() {
        assertEquals(ApiOutcome.INVALID,this.service.register(null,(warning,receipt)->{ }).outcome());
        assertEquals(ApiOutcome.INVALID,this.service.register(VillagerWarningService.HOLDER,null).outcome());
        assertEquals(ApiOutcome.UNAUTHORIZED,this.service.register(new PluginKey("unrelated-plugin"),(warning,receipt)->{ }).outcome());
        this.thread=false;
        assertEquals("server_thread_required",this.service.register(VillagerWarningService.HOLDER,(warning,receipt)->{ }).code());
    }

    private boolean present(){return this.service.present(ACTOR,Optional.of(CHARACTER),PLAYER,"Hey! That's not your house!");}
    private static VillagerResidentProfile profile(UUID character){return new VillagerResidentProfile(character,"Opal",ACTOR,
        new OwnerKey("epicai-villagers","fixture"),"world:1:64:1","stone_mason","Stone Mason","female",
        VillagerScheduleKind.STANDARD,"village",0L);}
}
