package ai.epic.villagers;
import ai.epic.core.api.*;
import ai.epic.core.api.world.*;
import java.util.*;
/** Records original tree submissions, reads and cancellations for Villagers tests. A test may
 * supply pending, present or failed exact status reads independently of the initial admission. */
public final class FakeTrees implements TreeService {
    public final List<TreeGrowthRequest> growthRequests=new ArrayList<>();
    public java.util.function.Function<TreeGrowthRequest,ApiResult<TreeGrowthEnvelope>> growth;
    @Override public ApiResult<TreeGrowthEnvelope> growthEnvelope(TreeGrowthRequest request){growthRequests.add(request);return growth==null
        ?ApiResult.success(new TreeGrowthEnvelope(request,TreeGrowthEnvelope.State.UNKNOWN,List.of(),Set.of(),"",0,"fixture_unknown",java.time.Instant.EPOCH)):growth.apply(request);}
    public final List<TreeFellingRequest> submissions=new ArrayList<>();
    public final List<WorldActionRequestId> cancellations=new ArrayList<>();
    public final Map<WorldActionRequestId,TreeFellingStatus> statuses=new HashMap<>();
    public final Map<WorldActionRequestId,TreeFellingReceipt> receipts=new HashMap<>();
    public java.util.function.Function<TreeFellingRequest,ApiResult<WorldActionRequestId>> admission;
    public java.util.function.Function<WorldActionRequestId,ApiResult<TreeFellingStatus>> statusRead;
    public java.util.function.Function<WorldActionRequestId,ApiResult<TreeFellingStatus>> cancellation;
    @Override public ApiResult<WorldActionRequestId> fell(TreeFellingRequest request){submissions.add(request);return admission==null?ApiResult.accepted(request.requestId()):admission.apply(request);}
    @Override public ApiResult<TreeFellingStatus> status(WorldActionRequestId id){if(statusRead!=null)return statusRead.apply(id);return statuses.containsKey(id)?ApiResult.success(statuses.get(id)):ApiResult.failure(ApiOutcome.NOT_FOUND,"tree_not_found","fixture");}
    @Override public ApiResult<TreeFellingReceipt> receipt(WorldActionRequestId id){return receipts.containsKey(id)?ApiResult.success(receipts.get(id)):ApiResult.failure(ApiOutcome.UNAVAILABLE,"tree_evidence_pending","fixture");}
    @Override public ApiResult<TreeFellingStatus> cancel(PluginKey plugin,WorldActionRequestId id){cancellations.add(id);return cancellation==null?status(id):cancellation.apply(id);}
}
