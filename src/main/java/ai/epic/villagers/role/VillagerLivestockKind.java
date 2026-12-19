package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The village animals livestock roles keep, the role that keeps each, and the feed it breeds on.
 *
 * <p>A shepherd shears ready sheep and, like a rancher with cows and a swineherd with pigs, breeds
 * its herd while it is small, feeding two adults one of the {@link #feed()} items as a player
 * would (Core API 2.45 entity interactions). A weaver keeps sheep too, to shear them and no more
 * ({@link #shearsOnly}; "Weavers shear too"): a village has a weaver long before a shepherd,
 * and its string is made of their wool. Bukkit-free: species and items are namespaced keys;
 * the Paper adapter reads the matching entities. The first feed item is the one fetched from
 * village storage when the keeper carries none.</p>
 *
 * <p>Horses and camels are mounts. Farmers pen them, and breed a penned kind while fewer than
 * {@link #MOUNT_PEN_LIMIT} of it live in its pen (keep a pair, breed to four).
 * Their feed is vanilla's and is never manufactured for the purpose.</p>
 */
public enum VillagerLivestockKind {
    SHEEP("minecraft:sheep", Set.of("shepherd", "weaver"), true, "minecraft:wheat"),
    COW("minecraft:cow", Set.of("rancher"), false, "minecraft:wheat"),
    PIG("minecraft:pig", Set.of("swineherd"), false, "minecraft:carrot", "minecraft:potato", "minecraft:beetroot"),
    // Farmers stock this existing native species; no new profession is invented.
    CHICKEN("minecraft:chicken", Set.of(), false, "minecraft:wheat_seeds", "minecraft:melon_seeds",
        "minecraft:pumpkin_seeds", "minecraft:beetroot_seeds", "minecraft:torchflower_seeds", "minecraft:pitcher_pod"),
    // Golden carrots come first: they are the cheaper of a horse's two ordinary breeding foods.
    HORSE("minecraft:horse", Set.of(), false, "minecraft:golden_carrot", "minecraft:golden_apple"),
    CAMEL("minecraft:camel", Set.of(), false, "minecraft:cactus");

    /** A farmer stops breeding a penned mount kind once this many of it live in its pen. */
    public static final int MOUNT_PEN_LIMIT = 4;
    /**
     * Keepers that shear and do nothing else with their herd ("Weavers shear too": "A weaver shears
     * ready sheep near its village, as a shepherd does, with shears it gets like any other tool, and the wool goes to
     * the village chest."). Breeding, and the village wheat it takes, stays the shepherd's.
     */
    private static final Set<String> SHEAR_ONLY = Set.of("weaver");

    private final String entityType;
    private final Set<String> keepers;
    private final boolean shorn;
    private final List<ItemKey> feed;

    VillagerLivestockKind(final String entityType, final Set<String> keepers, final boolean shorn, final String... feed) {
        this.entityType = entityType;
        this.keepers = keepers;
        this.shorn = shorn;
        this.feed = Arrays.stream(feed).map(ItemKey::new).toList();
    }

    /** @return the animal's entity type key, such as {@code minecraft:sheep} */
    public String entityType() {
        return this.entityType;
    }

    /** @return whether its keeper shears it */
    public boolean shorn() {
        return this.shorn;
    }

    /** @return the items that put an adult in love, the one fetched from storage first */
    public List<ItemKey> feed() {
        return this.feed;
    }
    /** Whether this kind needs the wider physical mount enclosure and actual native ownership checks. */
    public boolean mount() { return this==HORSE || this==CAMEL; }

    /**
     * Finds the animals a role keeps.
     *
     * @param roleId profession identifier, possibly null
     * @return the kept animal, or empty for a role that keeps none
     */
    public static Optional<VillagerLivestockKind> keptBy(final String roleId) {
        if (roleId == null) {
            return Optional.empty();
        }
        final String role = roleId.trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(kind -> kind.keepers.contains(role)).findFirst();
    }

    /**
     * Reports whether a keeper only shears: it gets no breeding session for the animals it keeps.
     *
     * @param roleId profession identifier, possibly null
     * @return true for {@code weaver}; false for every other keeper and for a role that keeps nothing
     */
    public static boolean shearsOnly(final String roleId) {
        return roleId != null && SHEAR_ONLY.contains(roleId.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Finds the kind of an entity type.
     *
     * @param entityType namespaced entity type key
     * @return the kind, or empty for an animal no role keeps
     */
    public static Optional<VillagerLivestockKind> forEntityType(final String entityType) {
        return Arrays.stream(values()).filter(kind -> kind.entityType.equals(entityType)).findFirst();
    }
}
