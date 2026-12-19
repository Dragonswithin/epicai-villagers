package ai.epic.villagers.core;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorPage;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One bounded pass over the actors Villagers owns in Core's registry.
 *
 * <p>Core pages the actors a plugin may direct ({@code actors().listControlled}, API 2.47) 200
 * at a time from its weakly consistent registry; this walks every page and keeps only summaries
 * whose owner key is in the Villagers namespace, dropping any another plugin delegated to
 * Villagers, which the population logic never adopts. A listing that stops early
 * (registry still initializing, a rejected page, or more than {@link #MAXIMUM_PAGES} pages) is
 * reported {@code incomplete} so population logic treats it as unknown rather than as an empty
 * village: provisioning against an incomplete listing would duplicate residents.</p>
 *
 * @param actors Villagers-owned summaries in stable actor-id order
 * @param complete whether every registry page was read
 * @param failureCode Core's code for the page that stopped the listing, or {@code ok}
 */
public record VillagerActorListing(
    List<ActorSummary> actors,
    boolean complete,
    String failureCode
) {
    /** Core's documented page bound. */
    public static final int PAGE_SIZE = 200;
    /** Pages read before a listing is abandoned as incomplete. */
    public static final int MAXIMUM_PAGES = 64;

    /** Defensively copies the summaries. */
    public VillagerActorListing {
        actors = List.copyOf(Objects.requireNonNull(actors, "actors"));
        failureCode = Objects.requireNonNull(failureCode, "failureCode");
    }

    /**
     * Reads the registry; safe on any thread because registry reads are immutable.
     *
     * @param service Core actor service
     * @return the Villagers-owned actors and whether the walk completed
     */
    public static VillagerActorListing read(final ActorService service) {
        final List<ActorSummary> owned = new ArrayList<>();
        Optional<ActorId> cursor = Optional.empty();
        for (int page = 0; page < MAXIMUM_PAGES; page++) {
            final ApiResult<ActorPage> result = service.listControlled(VillagerOwnership.PLUGIN_KEY, cursor, PAGE_SIZE);
            if (!result.succeeded()) {
                return new VillagerActorListing(owned, false, result.code());
            }
            final ActorPage current = result.value().orElseThrow();
            for (ActorSummary summary : current.actors()) {
                if (VillagerOwnership.owns(summary.ownerKey())) {
                    owned.add(summary);
                }
            }
            if (current.nextAfter().isEmpty()) {
                return new VillagerActorListing(owned, true, "ok");
            }
            cursor = current.nextAfter();
        }
        return new VillagerActorListing(owned, false, "listing_page_limit");
    }
}
