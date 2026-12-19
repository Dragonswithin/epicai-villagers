package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.*;
import ai.epic.core.api.trade.*;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.*;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/** UUID-only actual direct contacts. Absence is certified only for incarnations born under this live subscription. */
final class VillagerPlayerRecognition {
    record Fact(UUID identity,boolean known,boolean complete) { }
    private final VillagerDatabase database;
    private final Function<ActorId,Optional<VillagerResident>> resident;
    private final Function<ExchangeRequestId,Optional<CompletedTradeRecord>> exchanges;
    private final LongSupplier clock;
    private final Logger logger;
    private final Set<UUID> broken=new HashSet<>();
    private long started=Long.MAX_VALUE,gapAt=Long.MIN_VALUE;
    VillagerPlayerRecognition(VillagerDatabase database,Function<ActorId,Optional<VillagerResident>> resident,
        Function<ExchangeRequestId,Optional<CompletedTradeRecord>> exchanges,LongSupplier clock,Logger logger) {
        this.database=database;this.resident=resident;this.exchanges=exchanges;this.clock=clock;this.logger=logger;
    }
    /** Called after subscription opens and before population admission; never assumes downtime coverage. */
    void start() { this.started=this.clock.getAsLong();this.broken.clear(); }
    Optional<Fact> read(ActorId actor,UUID player) {
        final var found=this.resident.apply(actor);
        if(found.isEmpty()) { return Optional.empty(); }
        final var view=found.orElseThrow();
        boolean known=false;
        try {
            known=this.database.read(c->{try(var query=c.prepareStatement("SELECT 1 FROM resident_player_contacts WHERE identity_id=? AND player_id=?")) {
                query.setString(1,view.identityId().toString());query.setString(2,player.toString());try(var row=query.executeQuery()){return row.next();}
            }});
        }catch(IOException failure) { this.lost(view.identityId(),failure); }
        return Optional.of(new Fact(view.identityId(),known,view.createdAtMillis()>this.started && view.createdAtMillis()>this.gapAt && !this.broken.contains(view.identityId())));
    }
    void onEvent(CoreEvent event) {
        try {
            if(event.detail().orElse(null) instanceof CoreEventDetail.PlayerInteraction interaction) {
                if(event.actorId().isPresent()) { this.met(event.actorId().orElseThrow(),interaction.playerId(),event.occurredAt().toEpochMilli()); }
                else { this.gap(); }
            }else if(event.kind()==CoreEventKind.EXCHANGE && event.detail().orElse(null) instanceof CoreEventDetail.RequestEnded end && end.completed()) {
                final var id=event.stableReference().map(UUID::fromString).map(ExchangeRequestId::new);
                final var record=id.flatMap(this.exchanges);
                if(record.isEmpty()) { event.actorId().ifPresentOrElse(actor->this.resident.apply(actor).ifPresentOrElse(view->this.broken.add(view.identityId()),this::gap),this::gap);return; }
                final var trade=record.orElseThrow();
                this.party(trade.first(),trade.second(),trade.completedAt().toEpochMilli());
                this.party(trade.second(),trade.first(),trade.completedAt().toEpochMilli());
            }
        }catch(RuntimeException failure) { this.gap();this.logger.warning("Direct-contact evidence failed; unfamiliar-player policy stays UNKNOWN: "+failure.getClass().getSimpleName()); }
    }
    private void party(ExchangeParty actor,ExchangeParty player,long time) {
        if(actor.kind()==ExchangePartyKind.ACTOR && player.kind()==ExchangePartyKind.PLAYER) {
            this.met(new ActorId(UUID.fromString(actor.stableId())),UUID.fromString(player.stableId()),time);
        }
    }
    private void met(ActorId actor,UUID player,long time) {
        final var found=this.resident.apply(actor);
        if(found.isEmpty()) { this.gap();return; }
        final var view=found.orElseThrow();
        if(time<view.createdAtMillis()) { this.broken.add(view.identityId());return; } // Late old-body event cannot become new-character recognition.
        try {
            this.database.write(c->{try(var insert=c.prepareStatement("INSERT OR IGNORE INTO resident_player_contacts(identity_id,player_id) VALUES(?,?)")) {
                insert.setString(1,view.identityId().toString());insert.setString(2,player.toString());insert.executeUpdate();
            }});
        }catch(IOException failure) { this.lost(view.identityId(),failure); }
    }
    private void lost(UUID identity,IOException failure) {
        if(this.broken.add(identity)) { this.logger.warning("Direct contacts unavailable for "+identity+"; absence stays UNKNOWN: "+failure.getMessage()); }
    }
    private void gap() { this.gapAt=Math.max(this.gapAt,this.clock.getAsLong()); }
}
