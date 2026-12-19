package ai.epic.villagers.wall;

import ai.epic.villagers.role.VillagerRecipeBook;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The blocks a village builds its wall and light posts from, matched to its kind of village so
 * the wall blends in with its buildings, the same all the way round but for the
 * wood of its wooden pieces.
 *
 * <p>A wall column is {@link #base} two blocks high with {@link #top} on it, a fence or wall
 * block, and {@link #light} on top of the fence every few blocks; a gate is {@link #gate} at the
 * foot with an opening above it. A light post is {@link #post} three high with {@link #light} on
 * top. {@link #of} picks the palette from the biome at the village center.</p>
 *
 * <p>The palette names one wood, but a wooden piece (a fence, a fence gate, planks) may be of any wood a crafter
 * works ({@link VillagerRecipeBook#WOODS}; "Any wood on hand": "The wall
 * uses fence made from whichever logs the village holds. One wall may then show more than one kind of wood.").
 * {@link #sameWoodenPiece} says a cell holding the piece in another wood is built, {@link #inAnyWood} lists the piece
 * in every wood for a builder's need, and {@link #woodToAsk} picks the wood a crafter is asked for from what the
 * village holds. Stone pieces and lights are only ever themselves. Block and item keys are plain namespaced
 * strings. Bukkit-free and pure.</p>
 *
 * @param base the two stacked blocks of each wall column
 * @param top the fence or wall block on the base
 * @param gate the gate block in each opening
 * @param light the torch or lantern on top of the fence and of each light post
 * @param post the fence a light post is built from
 */
public record VillagerWallPalette(String base, String top, String gate, String light, String post) {
    /** Plains and every village kind not named below: cobblestone with oak. */
    public static final VillagerWallPalette PLAINS = new VillagerWallPalette(
        "minecraft:cobblestone", "minecraft:oak_fence", "minecraft:oak_fence_gate", "minecraft:torch", "minecraft:oak_fence"
    );
    /** Desert: smooth sandstone with a sandstone wall and birch gates. */
    public static final VillagerWallPalette DESERT = new VillagerWallPalette(
        "minecraft:smooth_sandstone", "minecraft:sandstone_wall", "minecraft:birch_fence_gate", "minecraft:torch",
        "minecraft:birch_fence"
    );
    /** Savanna: acacia. */
    public static final VillagerWallPalette SAVANNA = new VillagerWallPalette(
        "minecraft:acacia_planks", "minecraft:acacia_fence", "minecraft:acacia_fence_gate", "minecraft:torch",
        "minecraft:acacia_fence"
    );
    /** Taiga: cobblestone with spruce and lanterns. */
    public static final VillagerWallPalette TAIGA = new VillagerWallPalette(
        "minecraft:cobblestone", "minecraft:spruce_fence", "minecraft:spruce_fence_gate", "minecraft:lantern",
        "minecraft:spruce_fence"
    );
    /** Snowy: spruce planks with spruce fences and lanterns. */
    public static final VillagerWallPalette SNOWY = new VillagerWallPalette(
        "minecraft:spruce_planks", "minecraft:spruce_fence", "minecraft:spruce_fence_gate", "minecraft:lantern",
        "minecraft:spruce_fence"
    );

    /**
     * Picks a village's palette from the biome at its center.
     *
     * @param biomeKey the namespaced biome key, such as {@code minecraft:snowy_plains}
     * @return the matching palette, {@link #PLAINS} for any other biome
     */
    public static VillagerWallPalette of(final String biomeKey) {
        final String biome = biomeKey == null ? "" : biomeKey.toLowerCase(Locale.ROOT);
        if (biome.contains("snowy") || biome.contains("ice") || biome.contains("frozen") || biome.contains("grove")) {
            return SNOWY;
        }
        if (biome.contains("desert") || biome.contains("badlands")) {
            return DESERT;
        }
        if (biome.contains("savanna")) {
            return SAVANNA;
        }
        if (biome.contains("taiga")) {
            return TAIGA;
        }
        return PLAINS;
    }

    /** What a wooden piece's key ends in after its wood: the pieces a wall may hold in any wood. */
    private static final List<String> WOODEN_PIECES = List.of("_fence_gate", "_fence", "_planks");
    private static final String NAMESPACE = "minecraft:";

    /**
     * Reports whether two block or item keys are the same wooden wall piece, in the same wood or another.
     *
     * @param planned the key the palette names, without block states
     * @param other the key of what stands in the cell or lies in a pocket, without block states
     * @return true for two fences, two fence gates or two kinds of planks of woods a crafter works; false for
     *     anything else, the same stone block twice included
     */
    public static boolean sameWoodenPiece(final String planned, final String other) {
        final String piece = piece(planned);
        return piece != null && piece.equals(piece(other));
    }

    /**
     * Lists a wall piece in every wood it may be built of.
     *
     * @param key a block or item key the palette names, without block states
     * @return the key itself first, then the same piece in every other wood, the commonest first; the key alone when
     *     it is no wooden piece
     */
    public static List<String> inAnyWood(final String key) {
        final String piece = piece(key);
        if (piece == null) {
            return List.of(key);
        }
        final List<String> keys = new ArrayList<>(List.of(key));
        for (String wood : VillagerRecipeBook.WOODS) {
            if (!key.equals(NAMESPACE + wood + piece)) {
                keys.add(NAMESPACE + wood + piece);
            }
        }
        return List.copyOf(keys);
    }

    /**
     * Picks the wood a crafter is asked to make a wall piece of: the palette's own while the village holds a log or
     * a plank of it, otherwise the wood whose logs and planks the village holds most of, the commonest wood first
     * among equals, and the palette's own again when it holds none at all.
     *
     * @param key a block or item key the palette names, without block states
     * @param held what the village holds, by item key; only {@code _log} and {@code _planks} keys are read
     * @return the piece's key in the wood to ask for; the key itself when it is no wooden piece
     */
    public static String woodToAsk(final String key, final Map<String, Integer> held) {
        final String piece = piece(key);
        if (piece == null) {
            return key;
        }
        String ask = key.substring(NAMESPACE.length(), key.length() - piece.length());
        int most = wood(held, ask);
        if (most > 0) {
            return key;
        }
        for (String wood : VillagerRecipeBook.WOODS) {
            if (wood(held, wood) > most) {
                ask = wood;
                most = wood(held, wood);
            }
        }
        return NAMESPACE + ask + piece;
    }

    /** How many logs and planks of a wood are held. */
    private static int wood(final Map<String, Integer> held, final String wood) {
        return held.getOrDefault(NAMESPACE + wood + "_log", 0) + held.getOrDefault(NAMESPACE + wood + "_planks", 0);
    }

    /** The ending of a wooden wall piece's key, null for any other key. */
    private static String piece(final String key) {
        if (key == null || !key.startsWith(NAMESPACE)) {
            return null;
        }
        for (String piece : WOODEN_PIECES) {
            if (key.endsWith(piece)
                && VillagerRecipeBook.WOODS.contains(key.substring(NAMESPACE.length(), key.length() - piece.length()))) {
                return piece;
            }
        }
        return null;
    }
}
