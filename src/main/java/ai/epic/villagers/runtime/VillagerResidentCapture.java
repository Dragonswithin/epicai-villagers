package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.RandomAccess;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Immutable result of one reconciliation pass: every live resident view plus the villages they
 * form. Each capture indexes its own immutable membership when a caller first requests a lookup.
 * Village centers retain the first member's original {@link Location}; their geometry is read by
 * the caller. The reconciler reports an unfinished registry read through {@link #incomplete(long)}.
 *
 * @param residents live resident views
 * @param complete whether the pass read Core's complete registry
 * @param capturedTick server tick of the pass
 */
public record VillagerResidentCapture(
    List<VillagerResidentView> residents,
    boolean complete,
    long capturedTick
) {
    /** Defensively copies the views. */
    public VillagerResidentCapture {
        residents = new Members(List.copyOf(Objects.requireNonNull(residents, "residents")));
    }

    /** @return the immutable list of residents in original capture order */
    public List<VillagerResidentView> residents() {
        return members().views;
    }

    private Members members() {
        return (Members) this.residents;
    }

    /** @return an incomplete capture with no residents */
    public static VillagerResidentCapture incomplete(final long tick) {
        return new VillagerResidentCapture(List.of(), false, tick);
    }

    /**
     * Looks up one resident view.
     *
     * @param actorId actor identity
     * @return the view or empty
     */
    public Optional<VillagerResidentView> byActor(final ActorId actorId) {
        return actorId == null ? Optional.empty() : Optional.ofNullable(members().byActor().get(actorId));
    }

    /** @return immutable village map with the first observed world and center and every homestead in capture order */
    public Map<String, Village> villages() {
        return members().villages();
    }

    /**
     * The record component remains a list with the original views and value semantics.
     * The two derived lookups belong to that capture only. Each publishes a fully built map;
     * neither retains a route, a derived position nor a live actor state.
     */
    private static final class Members extends AbstractList<VillagerResidentView> implements RandomAccess {
        private final List<VillagerResidentView> views;
        private volatile Map<ActorId, VillagerResidentView> actors;
        private volatile Map<String, Village> villages;

        private Members(final List<VillagerResidentView> views) {
            this.views = views;
        }

        @Override public VillagerResidentView get(final int index) { return views.get(index); }
        @Override public int size() { return views.size(); }

        private Map<ActorId, VillagerResidentView> byActor() {
            final var known = this.actors;
            if (known != null) return known;
            final Map<ActorId, VillagerResidentView> first = HashMap.newHashMap(views.size());
            for (final VillagerResidentView view : views) first.putIfAbsent(view.actorId(), view);
            this.actors = first;
            return first;
        }

        private Map<String, Village> villages() {
            final var known = this.villages;
            if (known != null) return known;
            final Map<String, List<VillagerResidentView>> groups = new LinkedHashMap<>();
            for (final VillagerResidentView view : views) {
                groups.computeIfAbsent(view.villageKey(), ignored -> new ArrayList<>()).add(view);
            }
            final Map<String, Village> completed = new LinkedHashMap<>();
            groups.forEach((key, group) -> {
                final VillagerResidentView first = group.getFirst();
                completed.put(key, new Village(key, first.world(), first.villageCenter(),
                    group.stream().map(view -> view.resident().owner()).toList()));
            });
            final var result = Map.copyOf(completed);
            this.villages = result;
            return result;
        }
    }

    /**
     * One village formed by the captured residents.
     *
     * @param key cluster key
     * @param world loaded world
     * @param center shared center
     * @param homesteads bed owner keys of its residents
     */
    public record Village(
        String key,
        World world,
        Location center,
        List<VillageBedOwnerKey> homesteads
    ) {
        /** Defensively copies the homesteads. */
        public Village {
            homesteads = List.copyOf(Objects.requireNonNull(homesteads, "homesteads"));
        }

        /** @return the area its guards defend, reaching every home ({@link VillagerDefendedArea}) */
        public VillagerDefendedArea defendedArea() {
            return VillagerDefendedArea.around(this.center, this.homesteads);
        }
    }
}
