package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.CraftReceipt;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.RecipeKey;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/** Own-craft provenance, never bed stock. Unresolved submission/receipt evidence forbids automatic duplicate craft. */
final class VillagerGuestBedCraftProofs {
    enum State { UNKNOWN, PENDING, READY }
    record Proof(UUID identity, UUID world, ActorId actor, UUID intent, Optional<CraftRequestId> request,
        RecipeKey recipe, int crafts, State state, Optional<UUID> firstStrawCraft, String ownEvidence, String evidence) { }
    private record Observed(VillagerResidentView view, UUID intent, VillagerCraftEvidence receipt) { }
    private final VillagerDatabase database;
    private final Logger logger;
    private final Map<UUID,Proof> proofs = new HashMap<>();
    private final Map<UUID,Observed> observed = new HashMap<>();
    private final java.util.Set<UUID> warned = new java.util.HashSet<>();
    private boolean readable;

    VillagerGuestBedCraftProofs(final VillagerDatabase database, final Logger logger) {
        this.database=database;
        this.logger=logger;
        try {
            database.read(connection -> {
                try (var query=connection.prepareStatement("SELECT identity_id,world_id,actor_id,intent_id,craft_id,recipe,crafts,state,first_straw_craft,own_evidence,evidence FROM guest_bed_crafts");
                    var row=query.executeQuery()) {
                    while (row.next()) {
                        final var proof=new Proof(UUID.fromString(row.getString(1)),UUID.fromString(row.getString(2)),
                            new ActorId(UUID.fromString(row.getString(3))),UUID.fromString(row.getString(4)),
                            uuid(row.getString(5)).map(CraftRequestId::new),new RecipeKey(row.getString(6)),row.getInt(7),
                            State.valueOf(row.getString(8)),uuid(row.getString(9)),row.getString(10),row.getString(11));
                        this.proofs.put(proof.identity(),proof);
                    }
                }
                return null;
            });
            this.readable=true;
        } catch (IOException failure) { logger.warning("Own guest-bed craft provenance is unavailable; no duplicate craft: "+failure.getMessage()); }
    }

    boolean crafted(final UUID identity) {
        return this.readable && Optional.ofNullable(this.proofs.get(identity)).map(proof -> proof.firstStrawCraft().isPresent()).orElse(false);
    }
    boolean blocked(final UUID identity) {
        return !this.readable || Optional.ofNullable(this.proofs.get(identity)).map(proof -> proof.state()!=State.READY).orElse(false);
    }
    List<Proof> pending() { return this.proofs.values().stream().filter(proof -> proof.state()!=State.READY).toList(); }

    Optional<Proof> unresolved(final UUID identity) { return Optional.ofNullable(this.proofs.get(identity)).filter(proof->proof.state()!=State.READY); }
    List<Proof> ready() { return this.proofs.values().stream().filter(proof->proof.state()==State.READY).toList(); }
    boolean resolved(final UUID identity,final UUID intent) { return Optional.ofNullable(this.proofs.get(identity)).map(proof->proof.intent().equals(intent) && proof.state()==State.READY).orElse(false); }

    String report(final UUID identity) {
        final var proof=this.proofs.get(identity);
        return "own_craft="+(!this.readable ? "unavailable" : proof==null ? "not_observed" : proof.state()
            +" recipe="+proof.recipe().value()+" request="+proof.request().map(Object::toString).orElse("uncaptured")
            +" first_straw="+proof.firstStrawCraft().map(Object::toString).orElse("none"));
    }

    Optional<UUID> begin(final VillagerResidentView view, final RecipeKey recipe, final int crafts) {
        final UUID identity=view.resident().identityId();
        if (this.blocked(identity)) { return Optional.empty(); }
        final var previous=this.proofs.get(identity);
        final UUID intent=UUID.randomUUID();
        return this.save(new Proof(identity,view.resident().owner().worldUuid(),view.actorId(),intent,Optional.empty(),recipe,crafts,
            State.UNKNOWN,previous==null ? Optional.empty() : previous.firstStrawCraft(),previous==null ? "" : previous.ownEvidence(),
            "Intent persisted before submit; no outcome or physical stock inferred.")) ? Optional.of(intent) : Optional.empty();
    }

    boolean replanRefused(final UUID identity,final UUID intent,final RecipeKey recipe,final int crafts) {
        final var previous=this.proofs.get(identity);
        if(previous==null || !previous.intent().equals(intent) || previous.state()==State.READY) { return false; }
        if(previous.recipe().equals(recipe) && previous.crafts()==crafts) { return true; }
        return this.save(new Proof(identity,previous.world(),previous.actor(),intent,Optional.empty(),recipe,crafts,State.PENDING,
            previous.firstStrawCraft(),previous.ownEvidence(),"Owner replanned a proven unadmitted step; no completion inferred."));
    }

    void accepted(final UUID identity, final UUID intent, final CraftRequestId request) {
        final var proof=this.proofs.get(identity);
        if (proof!=null && proof.intent().equals(intent)) {
            if(proof.state()==State.PENDING && proof.request().equals(Optional.of(request))) { return; }
            this.save(new Proof(identity,proof.world(),proof.actor(),intent,Optional.of(request),proof.recipe(),proof.crafts(),State.PENDING,
                proof.firstStrawCraft(),proof.ownEvidence(),"Original derived Core craft id associated with this persisted intent; observed receipt still required."));
        }
    }

    void unknown(final UUID identity, final String why) {
        final var proof=this.proofs.get(identity);
        if (proof!=null && proof.state()!=State.READY) {
            this.save(new Proof(identity,proof.world(),proof.actor(),proof.intent(),proof.request(),proof.recipe(),proof.crafts(),State.UNKNOWN,
                proof.firstStrawCraft(),proof.ownEvidence(),why));
            if (this.warned.add(identity)) {
                this.logger.warning("Character "+identity+" has unresolved own straw-bed craft evidence: "+why
                    +" No automatic duplicate craft/refund; actual carried/placed bedding and other behavior remain independent.");
            }
        }
    }

    void notAccepted(final UUID identity, final UUID intent) {
        final var proof=this.proofs.get(identity);
        if (proof==null || !proof.intent().equals(intent)) { return; }
        if (proof.firstStrawCraft().isPresent()) {
            this.save(new Proof(identity,proof.world(),proof.actor(),intent,Optional.empty(),proof.recipe(),proof.crafts(),State.READY,
                proof.firstStrawCraft(),proof.ownEvidence(),"Current request was refused/cancelled before commit; no refund."));
            return;
        }
        try {
            this.database.write(connection -> { try (var delete=connection.prepareStatement("DELETE FROM guest_bed_crafts WHERE identity_id=? AND intent_id=?")) {
                delete.setString(1,identity.toString()); delete.setString(2,intent.toString()); delete.executeUpdate();
            }});
            this.proofs.remove(identity);
        } catch (IOException failure) { this.logger.warning("Unaccepted guest-bed craft intent remains unresolved: "+failure.getMessage()); }
    }

    boolean completed(final VillagerResidentView view, final UUID intent, final VillagerCraftEvidence receipt) {
        final var proof=this.proofs.get(view.resident().identityId());
        if (proof==null || !proof.intent().equals(intent) || !proof.actor().equals(view.actorId()) || !receipt.actor().equals(view.actorId())
            || !proof.world().equals(view.resident().owner().worldUuid()) || !receipt.recipe().equals(proof.recipe()) || receipt.crafted()!=proof.crafts()
            || proof.request().isPresent() && !proof.request().orElseThrow().equals(new CraftRequestId(receipt.craft()))
            || receipt.completedAt().toEpochMilli()<view.resident().createdAtMillis()) { return false; }
        final boolean straw=receipt.recipe().value().equals("minecraft:straw_bed");
        if (straw && (receipt.made().keySet().stream().anyMatch(item -> !item.value().equals("minecraft:straw_bed"))
            || receipt.consumed().keySet().stream().anyMatch(item -> !item.value().equals("minecraft:hay_block"))
            || receipt.made().values().stream().mapToLong(Integer::longValue).sum()!=4L*receipt.crafted()
            || receipt.consumed().values().stream().mapToLong(Integer::longValue).sum()!=3L*receipt.crafted())) { return false; }
        this.observed.put(proof.identity(),new Observed(view,intent,receipt));
        final Optional<UUID> first=proof.firstStrawCraft().or(()->straw ? Optional.of(receipt.craft()) : Optional.empty());
        final String own=proof.firstStrawCraft().isEmpty() && straw ? receipt.raw() : proof.ownEvidence();
        if (this.save(new Proof(proof.identity(),proof.world(),proof.actor(),intent,Optional.of(new CraftRequestId(receipt.craft())),proof.recipe(),proof.crafts(),
            State.READY,first,own,receipt.raw()))) { this.observed.remove(proof.identity()); }
        return true; // Actual terminal receipt frees the body even if the proof write must retry; no new craft is authorized.
    }

    void retryObserved() { for (Observed actual:List.copyOf(this.observed.values())) { this.completed(actual.view(),actual.intent(),actual.receipt()); } }

    private boolean save(final Proof proof) {
        try {
            this.database.write(connection -> {
                try (var save=connection.prepareStatement("INSERT INTO guest_bed_crafts(identity_id,world_id,actor_id,intent_id,craft_id,recipe,crafts,state,first_straw_craft,own_evidence,evidence)"
                    +" VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(identity_id) DO UPDATE SET world_id=excluded.world_id,actor_id=excluded.actor_id,"
                    +"intent_id=excluded.intent_id,craft_id=excluded.craft_id,recipe=excluded.recipe,crafts=excluded.crafts,state=excluded.state,"
                    +"first_straw_craft=excluded.first_straw_craft,own_evidence=excluded.own_evidence,evidence=excluded.evidence")) {
                    save.setString(1,proof.identity().toString()); save.setString(2,proof.world().toString()); save.setString(3,proof.actor().toString());
                    save.setString(4,proof.intent().toString()); save.setString(5,proof.request().map(id -> id.value().toString()).orElse(null));
                    save.setString(6,proof.recipe().value()); save.setInt(7,proof.crafts()); save.setString(8,proof.state().name());
                    save.setString(9,proof.firstStrawCraft().map(UUID::toString).orElse(null)); save.setString(10,proof.ownEvidence());
                    save.setString(11,proof.evidence()); save.executeUpdate();
                }
            });
            this.proofs.put(proof.identity(),proof);
            return true;
        } catch (IOException failure) {
            if (this.warned.add(proof.identity())) { this.logger.warning("Guest-bed own-craft provenance was not written: "+failure.getMessage()); }
            return false;
        }
    }
    private static Optional<UUID> uuid(final String text) { return text==null ? Optional.empty() : Optional.of(UUID.fromString(text)); }
}
