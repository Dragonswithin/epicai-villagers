package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Real SQLite consumption/rollback/reload, not simulated inventory or native UI acceptance. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlayerItemAuthorityTest {
    private final Instant[] now={Instant.parse("2026-11-17T21:00:00Z")};
    private final UUID character=UUID.randomUUID();
    private final VillagerPlayerItemAuthority.Intent original=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),
        new PluginKey("epicai-minds"),ActorId.random(),character,UUID.randomUUID(),UUID.randomUUID(),"minecraft:overworld",
        UUID.randomUUID(),VillagerPlayerItemAuthority.Act.CHAT_APPROVAL,now[0].plusSeconds(30),"exact canonical owner terms");
    private VillagerPlayerItemAuthority store(VillagerDatabase db){return new VillagerPlayerItemAuthority(db,()->now[0]);}
    private VillagerPlayerItemAuthority.Evidence act(){return new VillagerPlayerItemAuthority.Evidence(original.act(),original.player(),UUID.randomUUID());}

    @Test void consumesOneActualActDurablyBeforeGrantAndReplayNeverGrantsAgain(VillagerDatabase db)throws Exception {
        final var owner=store(db);assertTrue(owner.prepare(original));final var event=act();
        final var admitted=owner.decide(original,event,true).orElseThrow();assertTrue(admitted.movementAuthorized());
        assertEquals(VillagerPlayerItemAuthority.State.CLAIMED,admitted.entry().state());
        assertEquals(event,admitted.entry().evidence().orElseThrow());
        assertFalse(owner.decide(original,event,true).orElseThrow().movementAuthorized());
        assertTrue(owner.decide(original,act(),true).isEmpty(),"a different callback cannot spend consumed consent");
        final var persisted=store(db).get(original.offer()).orElseThrow();
        assertEquals(VillagerPlayerItemAuthority.State.REVIEW_REQUIRED,persisted.state());
        assertEquals(event,persisted.evidence().orElseThrow());assertEquals(original,persisted.intent());
    }

    @Test void restartLostReplyIsReviewAndCannotBeEscapedWithANewOfferNonce(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));final var event=act();
        assertTrue(owner.decide(original,event,true).orElseThrow().movementAuthorized());
        final var restarted=store(db);assertFalse(restarted.decide(original,event,true).orElseThrow().movementAuthorized());
        assertFalse(restarted.prepare(with(UUID.randomUUID(),original.expiresAt(),original.exactTerms())),"new key is not recovery");
        assertFalse(restarted.prepare(original));
    }

    @Test void failedPreparationOrConsumptionCannotLeakInMemoryPermission(VillagerDatabase db)throws Exception {
        final var owner=store(db);
        db.write(c->{try(var q=c.createStatement()){q.execute("CREATE TRIGGER deny_prepare BEFORE INSERT ON player_item_authorizations BEGIN SELECT RAISE(ABORT,'expected prepare failure'); END");}});
        assertFalse(owner.prepare(original));assertTrue(owner.get(original.offer()).isEmpty());
        db.write(c->{try(var q=c.createStatement()){q.execute("DROP TRIGGER deny_prepare");}});
        assertTrue(owner.prepare(original));
        db.write(c->{try(var q=c.createStatement()){q.execute("CREATE TRIGGER deny_claim BEFORE UPDATE ON player_item_authorizations BEGIN SELECT RAISE(ABORT,'expected claim failure'); END");}});
        final var event=act();assertTrue(owner.decide(original,event,true).isEmpty());
        assertEquals(VillagerPlayerItemAuthority.State.OPEN,owner.get(original.offer()).orElseThrow().state());
        assertEquals(VillagerPlayerItemAuthority.State.OPEN,store(db).get(original.offer()).orElseThrow().state());
        db.write(c->{try(var q=c.createStatement()){q.execute("DROP TRIGGER deny_claim");}});
        assertTrue(owner.decide(original,event,true).orElseThrow().movementAuthorized());
    }

    @Test void changedPriceTermsExpiryOrIdentityNeverReusesAnOffer(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));
        final var changed=with(original.offer(),original.expiresAt(),"different exact price or cargo");
        assertFalse(owner.prepare(changed));assertTrue(owner.decide(changed,act(),true).isEmpty());
        assertFalse(owner.prepare(with(original.offer(),original.expiresAt().plusSeconds(1),original.exactTerms())));
        final var wrong=new VillagerPlayerItemAuthority.Intent(original.offer(),original.holder(),original.actor(),UUID.randomUUID(),
            original.body(),original.world(),original.worldKey(),original.player(),original.act(),original.expiresAt(),original.exactTerms());
        assertTrue(owner.decide(wrong,act(),true).isEmpty());
    }

    @Test void wrongPlayerOrActCannotBeTreatedAsConsent(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));
        assertTrue(owner.decide(original,new VillagerPlayerItemAuthority.Evidence(original.act(),UUID.randomUUID(),UUID.randomUUID()),true).isEmpty());
        assertTrue(owner.decide(original,new VillagerPlayerItemAuthority.Evidence(VillagerPlayerItemAuthority.Act.GIFT_CLOSE,
            original.player(),UUID.randomUUID()),true).isEmpty());
        assertEquals(VillagerPlayerItemAuthority.State.OPEN,owner.get(original.offer()).orElseThrow().state());
    }

    @Test void expiryIsAbsoluteAndCannotBeRenewedByReloadOrPreparationReplay(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));now[0]=original.expiresAt();
        final var restarted=store(db);assertFalse(restarted.prepare(original));
        assertTrue(restarted.decide(original,act(),true).isEmpty());
        assertEquals(VillagerPlayerItemAuthority.State.EXPIRED,store(db).get(original.offer()).orElseThrow().state());
        assertFalse(owner.prepare(with(UUID.randomUUID(),now[0].plusSeconds(61),original.exactTerms())));
    }

    @Test void declineConsumesItsExactEventButGrantsNoMovement(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));final var event=act();
        assertFalse(owner.decide(original,event,false).orElseThrow().movementAuthorized());
        assertEquals(VillagerPlayerItemAuthority.State.DECLINED,owner.get(original.offer()).orElseThrow().state());
        assertFalse(store(db).decide(original,event,false).orElseThrow().movementAuthorized());
        assertTrue(owner.decide(original,event,true).isEmpty());
    }

    @Test void twoConcurrentOffersCannotAuthorizeConflictingMovement(VillagerDatabase db) {
        final var owner=store(db);final var second=with(UUID.randomUUID(),original.expiresAt(),"other original terms");
        assertTrue(owner.prepare(original));assertTrue(owner.prepare(second));
        assertTrue(owner.decide(original,act(),true).orElseThrow().movementAuthorized());
        assertTrue(owner.decide(second,act(),true).isEmpty());
    }

    @Test void corruptOrMissingAuthorityRemainsUnknownRatherThanFresh(VillagerDatabase db)throws Exception {
        final var owner=store(db);assertTrue(owner.prepare(original));
        db.write(c->{try(var q=c.createStatement()){q.executeUpdate("UPDATE player_item_authorizations SET payload_hash='wrong'");}});
        final var unreadable=store(db);assertFalse(unreadable.readable());assertTrue(unreadable.get(original.offer()).isEmpty());
        assertTrue(unreadable.decide(original,act(),true).isEmpty());assertFalse(unreadable.prepare(original));
    }

    @Test void bodyWorldKeyAndHolderArePartOfTheExactOriginalAuthority(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));
        final var changed=java.util.List.of(
            new VillagerPlayerItemAuthority.Intent(original.offer(),original.holder(),original.actor(),original.character(),
                UUID.randomUUID(),original.world(),original.worldKey(),original.player(),original.act(),original.expiresAt(),original.exactTerms()),
            new VillagerPlayerItemAuthority.Intent(original.offer(),original.holder(),original.actor(),original.character(),
                original.body(),UUID.randomUUID(),original.worldKey(),original.player(),original.act(),original.expiresAt(),original.exactTerms()),
            new VillagerPlayerItemAuthority.Intent(original.offer(),original.holder(),original.actor(),original.character(),
                original.body(),original.world(),"other:world",original.player(),original.act(),original.expiresAt(),original.exactTerms()),
            new VillagerPlayerItemAuthority.Intent(original.offer(),new PluginKey("different-holder"),original.actor(),original.character(),
                original.body(),original.world(),original.worldKey(),original.player(),original.act(),original.expiresAt(),original.exactTerms()));
        for(var altered:changed){assertTrue(owner.decide(altered,act(),true).isEmpty());}
        assertEquals(VillagerPlayerItemAuthority.State.OPEN,owner.get(original.offer()).orElseThrow().state());
    }

    @Test void allThreeCurrentPlayerActsUseTheSameEvidenceAdmission(VillagerDatabase db) {
        final var owner=store(db);
        // PLAYER_DROP is evidence that settles an existing chat gift offer; it never opens one.
        for(var kind:List.of(VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,VillagerPlayerItemAuthority.Act.CHAT_APPROVAL,
            VillagerPlayerItemAuthority.Act.GIFT_CLOSE)) {
            final var intent=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),original.holder(),ActorId.random(),UUID.randomUUID(),
                UUID.randomUUID(),original.world(),original.worldKey(),UUID.randomUUID(),kind,original.expiresAt(),original.exactTerms());
            assertTrue(owner.prepare(intent));
            final var evidence=new VillagerPlayerItemAuthority.Evidence(kind,intent.player(),UUID.randomUUID());
            assertTrue(owner.decide(intent,evidence,true).orElseThrow().movementAuthorized());
            assertFalse(owner.decide(intent,evidence,true).orElseThrow().movementAuthorized());
            assertEquals(evidence,store(db).get(intent.offer()).orElseThrow().evidence().orElseThrow());
        }
    }

    @Test void aGroundDropCannotOpenItsOwnOffer() {
        assertThrows(IllegalArgumentException.class,()->new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),original.holder(),
            ActorId.random(),UUID.randomUUID(),UUID.randomUUID(),original.world(),original.worldKey(),UUID.randomUUID(),
            VillagerPlayerItemAuthority.Act.PLAYER_DROP,original.expiresAt(),original.exactTerms()));
    }

    @Test void oneActualEventCannotBeAttachedToAnotherOfferOrPlayer(VillagerDatabase db) {
        final var owner=store(db);assertTrue(owner.prepare(original));final var evidence=act();
        assertTrue(owner.decide(original,evidence,true).orElseThrow().movementAuthorized());
        final var other=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),original.holder(),ActorId.random(),UUID.randomUUID(),
            UUID.randomUUID(),original.world(),original.worldKey(),UUID.randomUUID(),original.act(),original.expiresAt(),original.exactTerms());
        assertTrue(owner.prepare(other));
        assertTrue(owner.decide(other,new VillagerPlayerItemAuthority.Evidence(other.act(),other.player(),evidence.event()),true).isEmpty());
        assertEquals(VillagerPlayerItemAuthority.State.OPEN,owner.get(other.offer()).orElseThrow().state());
    }

    private VillagerPlayerItemAuthority.Intent with(UUID offer,Instant expiry,String terms){return new VillagerPlayerItemAuthority.Intent(
        offer,original.holder(),original.actor(),original.character(),original.body(),original.world(),original.worldKey(),original.player(),original.act(),expiry,terms);}
}
