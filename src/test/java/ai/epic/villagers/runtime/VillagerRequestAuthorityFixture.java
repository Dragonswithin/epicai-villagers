package ai.epic.villagers.runtime;

import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;

/** Trusted owner-stage fixture for runner/accounting tests; no public consent or native UI surrogate. */
final class VillagerRequestAuthorityFixture {
    boolean currentBody=true;
    private final VillagerPlayerItemAuthority authority;
    private final VillagerPlayerApprovals approvals;
    private final VillagerRequestRegistry registry;
    private final UUID body=UUID.randomUUID(),world=UUID.randomUUID();
    VillagerRequestAuthorityFixture(VillagerRequestRegistry registry,VillagerRequestRunner runner) {
        try {
            var database=VillagerDatabase.open(Files.createTempDirectory("villagers-owner-accounting-").resolve("state.db"));
            this.registry=registry;var now=Instant.now();
            this.authority=new VillagerPlayerItemAuthority(database,()->now);
            this.approvals=new VillagerPlayerApprovals(authority,new VillagerPlayerItemResults(database),registry,
                request->{throw new AssertionError("Runner fixture must not emulate the public offer producer.");},
                request->Optional.empty(),intent->currentBody&&intent.body().equals(body)&&intent.world().equals(world),
                (request,intent)->{throw new AssertionError("Runner fixture records an already judged owner stage.");},()->now);
            runner.approvals(approvals);
        }catch(Exception failure){throw new AssertionError(failure);}
    }
    VillagerPlayerApproval read(UUID offer,ai.epic.core.api.PluginKey holder,UUID player){return approvals.status(holder,offer,player).value().orElseThrow();}
    VillagerRequestStatus accept(VillagerResidentRequest request,long tick) {
        if(VillagerRequestPolicy.playerGives(request.action()).isEmpty()){return registry.accept(request,tick);}
        UUID offer=UUID.randomUUID();var intent=new VillagerPlayerItemAuthority.Intent(offer,request.holder(),request.actorId(),request.identityId(),
            body,world,"minecraft:overworld",request.playerId(),VillagerPlayerItemAuthority.Act.CHAT_APPROVAL,Instant.now().plusSeconds(20),request.toString());
        if(!authority.prepare(intent)||authority.decide(intent,new VillagerPlayerItemAuthority.Evidence(intent.act(),request.playerId(),UUID.randomUUID()),true)
            .filter(VillagerPlayerItemAuthority.Admission::movementAuthorized).isEmpty()){throw new AssertionError("Owner admission failed.");}
        return registry.accept(request,tick,new VillagerRequestId(offer),intent);
    }
}
