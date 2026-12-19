package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.*;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.*;

/** Full owner-selected logical task, not a guessed Core request/receipt or branch-ownership certificate. */
record VillagerTreeFellingIntent(UUID task,SubmissionKey key,UUID identity,ActorId actor,UUID body,String village,
    VillagerTreeBaseSurvey.Topology topology,VillagerTreeBaseSurvey.Root selected,BlockCoordinate base,
    Set<VillagerTreeBasePolicy.Key> retained,VillagerTreeBasePolicy.Replant replant,WorldActionAuthorization authorization) {
    VillagerTreeFellingIntent {
        Objects.requireNonNull(task);Objects.requireNonNull(key);Objects.requireNonNull(identity);Objects.requireNonNull(actor);Objects.requireNonNull(body);
        Objects.requireNonNull(village);Objects.requireNonNull(topology);Objects.requireNonNull(selected);Objects.requireNonNull(base);
        retained=Set.copyOf(retained);Objects.requireNonNull(replant);Objects.requireNonNull(authorization);
        if(village.isBlank()||!key.value().equals("villagers/tree-fell/"+task)||!topology.roots().contains(selected)||!selected.bases().contains(base)
            ||!authorization.submitter().equals(VillagerOwnership.PLUGIN_KEY)||!authorization.ownerKey().namespace().equals(VillagerOwnership.PLUGIN_KEY.value())
            ||!authorization.allowedKinds().contains(WorldActionKind.BREAK_BLOCK)
            ||retained.stream().anyMatch(root->!root.world().equals(topology.world())||!root.worldKey().equals(topology.worldKey())||root.root().equals(selected))
            ||!retained.containsAll(topology.roots().stream().filter(r->!r.equals(selected)).map(r->new VillagerTreeBasePolicy.Key(topology.world(),topology.worldKey(),r)).toList())
            ||!selected.bases().containsAll(replant.positions())||replant.item().isEmpty()&&!replant.positions().isEmpty()
            ||replant.item().isPresent()&&!replant.equals(VillagerTreeBasePolicy.replant(new VillagerTreeBasePolicy.Key(topology.world(),topology.worldKey(),selected),cell->true))) {
            throw new IllegalArgumentException("Incomplete/mismatched original tree owner intent.");
        }
    }
    static VillagerTreeFellingIntent plan(UUID task,VillagerResidentView view,VillagerTreeBasePolicy.Choice choice,BlockCoordinate base,
        VillagerTreeBasePolicy.Replant replant,WorldActionAuthorization authorization) {
        var candidate=choice.chosen().orElseThrow();
        if(!candidate.topology().world().equals(view.world().getUID())||!authorization.ownerKey().equals(view.snapshot().ownerKey())
            ||!view.resident().owner().ownerKey().equals(view.snapshot().ownerKey())||!view.resident().actorId().equals(view.snapshot().actorId())
            ||view.snapshot().position().filter(p->p.worldId().equals(candidate.topology().world())&&p.worldKey().equals(candidate.topology().worldKey())).isEmpty()) {
            throw new IllegalArgumentException("Tree/body/authority world mismatch.");
        }
        return new VillagerTreeFellingIntent(task,new SubmissionKey("villagers/tree-fell/"+task),view.resident().identityId(),view.actorId(),
            VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow(),view.villageKey(),candidate.topology(),candidate.root(),base,
            choice.retained(),replant,authorization);
    }
    TreeFellingRequest request() {
        final Set<BlockCoordinate> retainedCells=new HashSet<>();this.retained.forEach(root->retainedCells.addAll(root.root().bases()));
        return new TreeFellingRequest(this.actor,this.key,this.topology.world(),this.topology.worldKey(),this.base,this.selected.log(),this.selected.bases(),retainedCells,this.authorization);
    }
    boolean current(VillagerResidentView view,Instant now) {return sameOwnerBody(view)&&this.authorization.expiresAt().isAfter(now);}
    boolean sameOwnerBody(VillagerResidentView view) {
        return this.actor.equals(view.actorId())&&this.identity.equals(view.resident().identityId())&&this.village.equals(view.villageKey())
            &&this.body.equals(VillagerResidentDirectory.providerEntityId(view.snapshot()).orElse(null))&&view.snapshot().bindingAvailable()
            &&this.authorization.ownerKey().equals(view.snapshot().ownerKey())&&view.resident().owner().ownerKey().equals(view.snapshot().ownerKey())
            &&view.resident().actorId().equals(view.snapshot().actorId())
            &&this.topology.world().equals(view.world().getUID())&&view.snapshot().position()
                .filter(p->p.worldId().equals(this.topology.world())&&p.worldKey().equals(this.topology.worldKey())).isPresent();
    }
    /** Overlapping observed graphs/selected roots conflict; this does not reserve every other job or certify allowed logs. */
    boolean conflicts(VillagerTreeFellingIntent other) {
        return overlaps(other.topology, other.selected);
    }

    /** Uses the durable reservation's exact alias and connected-log rule for a surveyed candidate. */
    boolean overlaps(VillagerTreeBaseSurvey.Topology candidate, VillagerTreeBaseSurvey.Root root) {
        return this.topology.world().equals(candidate.world()) && (this.selected.bases().stream().anyMatch(root.bases()::contains)
            || this.topology.logs().stream().anyMatch(candidate.logs()::contains));
    }
}
