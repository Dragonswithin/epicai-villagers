package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerWait;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;

/**
 * What the running behaviours know of the villages and their residents, for a caller that may only look: the AI tools
 * ({@code ai.epic.villagers.tools}). {@link VillagerRuntimeHost#reads} hands out the one implementation,
 * {@link VillagerOwnerReads}.
 *
 * <p>Every read goes to the owner whose state it is, the same one the operator's commands ask, and leaves no trace: no
 * block, inventory or record changes, no search moves on and no chunk is loaded. At most an owner refreshes what it keeps
 * for its own next read, as the wall builders do with a village's wood when a wishlist is read. Where a chunk that would
 * tell is not loaded, the value says so. Villages and residents are those of the last reconciliation, at most two seconds
 * old while passes run. Server-thread only; the values returned are immutable.</p>
 */
public interface VillagerRuntimeReads {
    /** @return whether the behaviour passes run, and who has the residents */
    VillagerPassStatus passes();

    /** @return whether the villages rest because no player is online, so that no behaviour runs */
    boolean resting();

    /**
     * @param identityId a character
     * @return whether it is on the road from a forgotten village to another
     */
    boolean relocating(UUID identityId);

    /** @return the observed villages by key: those with a resident whose body the last reconciliation read */
    Map<String, Sight> villages();

    /**
     * @param villageKey village cluster key
     * @return its food, stores and open work, empty for a village not observed
     */
    Optional<VillageWork> village(String villageKey);

    /**
     * @param residents residents by actor
     * @return what each is doing now
     */
    Map<ActorId, Doing> doing(Collection<ActorId> residents);

    /**
     * @param resident a resident of the roster
     * @return what it does, wants, carries and waits for now
     */
    ResidentState resident(VillagerResident resident);

    /**
     * Who is up in an observed village.
     *
     * @param observed its residents whose bodies were read
     * @param active those of them in the active part of their day
     * @param alarm its alarm, empty while none is up
     */
    record Sight(int observed, int active, Optional<VillagerVillageAlert.Alarm> alarm) {
        /** Requires the alarm's presence to be decided. */
        public Sight {
            Objects.requireNonNull(alarm, "alarm");
        }
    }

    /**
     * One pit a village digs its dirt or sand from.
     *
     * @param x its lowest corner's block x
     * @param y its ground's top block
     * @param z its lowest corner's block z
     * @param cellsDone cells dug or passed over
     * @param cells cells it has
     * @param spent whether nothing more is dug here
     */
    record Pit(int x, int y, int z, int cellsDone, int cells, boolean spent) {
    }

    /**
     * What one observed village has and has to do.
     *
     * @param phases its residents by daily phase, in lower case
     * @param onDuty its guards on duty
     * @param food how it feeds itself, its chests counted and read among it
     * @param stored what its loaded storage chests hold
     * @param pieces pieces of its recorded plan, 0 before the plan is recorded
     * @param plan what the last check of that plan found, empty before one
     * @param groundToMend ground cells it has to mend
     * @param groundMendable those a builder may start now
     * @param repairItems items its repairs wait for or are put back with
     * @param pits its dirt and sand pits
     * @param wall its planned wall, empty before one is planned
     * @param frameWait the operator's line when its farm plots wait for a frame block, empty otherwise
     * @param plotsLack what each unbuilt farm plot still lacks, a line each; empty when the village's centre is not loaded,
     *     since its biome decides the frame
     * @param trees trees its foresters may weigh, empty until its woods were read
     * @param toolsLacked how many of its residents need each kind of tool or weapon and carry none
     * @param wishlistsUnread residents left out of {@code toolsLacked}, their wishlist not being readable
     */
    record VillageWork(
        SortedMap<String, Integer> phases,
        int onDuty,
        VillagerVillageFood food,
        Map<ItemKey, Integer> stored,
        int pieces,
        Optional<VillagerVillagePlans.Status> plan,
        int groundToMend,
        int groundMendable,
        Set<ItemKey> repairItems,
        List<Pit> pits,
        Optional<VillagerWallPlan> wall,
        Optional<String> frameWait,
        Optional<List<String>> plotsLack,
        OptionalInt trees,
        SortedMap<String, Integer> toolsLacked,
        int wishlistsUnread
    ) {
        /** Copies the collections. */
        public VillageWork {
            phases = java.util.Collections.unmodifiableSortedMap(new java.util.TreeMap<>(phases));
            Objects.requireNonNull(food, "food");
            stored = Map.copyOf(stored);
            Objects.requireNonNull(plan, "plan");
            repairItems = Set.copyOf(repairItems);
            pits = List.copyOf(pits);
            Objects.requireNonNull(wall, "wall");
            Objects.requireNonNull(frameWait, "frameWait");
            plotsLack = plotsLack.map(List::copyOf);
            Objects.requireNonNull(trees, "trees");
            toolsLacked = java.util.Collections.unmodifiableSortedMap(new java.util.TreeMap<>(toolsLacked));
        }
    }

    /**
     * What a resident is doing.
     *
     * @param activity its activity, as consumers of the resident service read it, or why there is none
     * @param drivenBy the task that has it, in the words {@code /epicaivillagers meet} uses, empty when none does
     */
    record Doing(ApiResult<VillagerResidentActivity> activity, Optional<String> drivenBy) {
        /** Requires both answers. */
        public Doing {
            Objects.requireNonNull(activity, "activity");
            Objects.requireNonNull(drivenBy, "drivenBy");
        }
    }

    /**
     * One resident in full.
     *
     * @param doing what it is doing
     * @param intentions what the last full pass had planned for it, or why that is not known
     * @param wishes what it wants and needs, or why that is not known
     * @param carried everything in its pockets, as {@code /epicaivillagers wishes} prints it, empty when it has no body to read
     * @param setAside what of that it carries for a player or a store; its wishes and the rules that make it wait do not count it
     * @param food its food bar, 0 to 20, empty when Core cannot read it
     * @param waits the rules that keep it waiting, those that stop everything first
     */
    record ResidentState(
        Doing doing,
        ApiResult<VillagerResidentPolicyActivity> intentions,
        ApiResult<List<VillagerWish>> wishes,
        Optional<Map<ItemKey, Integer>> carried,
        Map<ItemKey, Integer> setAside,
        OptionalInt food,
        List<VillagerWait> waits
    ) {
        /** Copies the collections. */
        public ResidentState {
            Objects.requireNonNull(doing, "doing");
            Objects.requireNonNull(intentions, "intentions");
            Objects.requireNonNull(wishes, "wishes");
            carried = carried.map(Map::copyOf);
            setAside = Map.copyOf(setAside);
            Objects.requireNonNull(food, "food");
            waits = List.copyOf(waits);
        }
    }
}
