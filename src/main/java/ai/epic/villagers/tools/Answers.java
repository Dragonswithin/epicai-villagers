package ai.epic.villagers.tools;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerWait;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Turns the plugin's own types into the plain values {@link ToolJson#write} accepts, in one way for every operation:
 * enum words in lower case as the commands print them, item keys as text, whole blocks for places; and words the villages
 * and lists that a change names in its effect. Stateless.
 */
final class Answers {
    /** Item kinds named in one answer; the rest are counted. */
    static final int MAX_ITEM_KINDS = 60;

    private Answers() {
    }

    /** @param value an enum constant @return its name in lower case */
    static String word(final Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    /** @param value a number that may be missing @return it, or null */
    static Object orNull(final OptionalLong value) {
        return value.isPresent() ? value.getAsLong() : null;
    }

    /** @param value a number that may be missing @return it, or null */
    static Object orNull(final OptionalInt value) {
        return value.isPresent() ? value.getAsInt() : null;
    }

    /**
     * Names a world.
     *
     * @param id its ID
     * @param worlds the loaded worlds
     * @return its name, null when it is not loaded, and its ID
     */
    static Map<String, Object> world(final UUID id, final Function<UUID, World> worlds) {
        final World world = worlds.apply(id);
        return ToolJson.object("world", world == null ? null : world.getName(), "worldId", id.toString());
    }

    /**
     * Places a bed.
     *
     * @param bed its owner key
     * @param worlds the loaded worlds
     * @return its world and block
     */
    static Map<String, Object> bed(final VillageBedOwnerKey bed, final Function<UUID, World> worlds) {
        final Map<String, Object> place = world(bed.worldUuid(), worlds);
        place.put("x", bed.bedX());
        place.put("y", bed.bedY());
        place.put("z", bed.bedZ());
        return place;
    }

    /**
     * Places a body or a goal.
     *
     * @param at a position Core gave
     * @param worlds the loaded worlds
     * @return its world and the block it lies in
     */
    static Map<String, Object> place(final WorldPosition at, final Function<UUID, World> worlds) {
        final Map<String, Object> place = world(at.worldId(), worlds);
        place.put("x", (int) Math.floor(at.x()));
        place.put("y", (int) Math.floor(at.y()));
        place.put("z", (int) Math.floor(at.z()));
        return place;
    }

    /**
     * Lists items, the most first.
     *
     * @param counts how many of each
     * @return the first {@link #MAX_ITEM_KINDS} kinds by item key
     */
    static Map<String, Object> items(final Map<ItemKey, Integer> counts) {
        final Map<String, Object> items = new LinkedHashMap<>();
        counts.entrySet().stream().filter(entry -> entry.getValue() > 0)
            .sorted(Map.Entry.<ItemKey, Integer>comparingByValue(Comparator.reverseOrder()).thenComparing(entry -> entry.getKey().value()))
            .limit(MAX_ITEM_KINDS).forEach(entry -> items.put(entry.getKey().value(), entry.getValue()));
        return items;
    }

    /**
     * Names a village within a sentence.
     *
     * @param id its key
     * @param names the name a consumer gave a village, by key
     * @return its name with its ID, or the ID alone for one without a name
     */
    static String village(final String id, final Function<String, Optional<String>> names) {
        return names.apply(id).map(name -> name + " (" + id + ")").orElse("the village " + id);
    }

    /** @param words one or more @return them as a sentence lists them, such as {@code a, b and c} */
    static String listed(final List<String> words) {
        return words.size() == 1 ? words.getFirst()
            : String.join(", ", words.subList(0, words.size() - 1)) + " and " + words.getLast();
    }

    /**
     * Describes a resident an unpark could not bring back yet.
     *
     * @param missing the resident with its tries
     * @param worlds the loaded worlds
     * @return why it is missing, since when, when the next try comes, the places that try asks for in their order, and from
     *     which try on its bed is one of them
     */
    static Map<String, Object> missing(final VillagerMissingResident missing, final Function<UUID, World> worlds) {
        final List<Map<String, Object>> places = new ArrayList<>();
        missing.place().ifPresent(at -> places.add(named("where it stood", place(at, worlds))));
        if (missing.atItsBed()) {
            places.add(named("its bed", bed(missing.resident().owner(), worlds)));
        }
        return ToolJson.object("why", missing.refusal(), "failedTries", missing.failures(), "since", missing.since().toString(),
            "triedNow", missing.trying(), "nextTryInSeconds", missing.trying() ? null : missing.secondsToNextTry(),
            "returnsTo", places, "itsBedFromTry", missing.place().isPresent() ? VillagerMissingResident.BED_FROM_TRY : 1,
            "goodsKept", missing.goodsKept());
    }

    private static Map<String, Object> named(final String name, final Map<String, Object> place) {
        final Map<String, Object> named = ToolJson.object("place", name);
        named.putAll(place);
        return named;
    }

    /** @param waits why something waits @return each rule with the value it was read at and what would satisfy it */
    static List<Map<String, Object>> waits(final List<VillagerWait> waits) {
        return waits.stream().map(wait -> ToolJson.object("rule", wait.rule(), "saw", wait.saw(), "satisfiedBy", wait.satisfiedBy())).toList();
    }
}
