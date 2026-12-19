package ai.epic.villagers.plan;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a repair needs to put a recorded block back: the item that places it, how many, the state to
 * name to Core, and whether it takes two cells (Core API 2.97: a placement names the block's state,
 * a player's choices only; a multi-item state takes that many items; a door or bed places both
 * cells from its lower half or foot).
 *
 * <p>{@link #item} is the block's own item, or its standing form for a block on a wall (a wall
 * torch from a torch, a wall sign from a sign, a wall banner, head or coral fan), dirt for a dirt
 * path (placed as dirt, then made a path with a shovel by {@code VillagerRepairs}), and empty for a
 * block no item places (fire, a portal). {@link #count} is how many items
 * the state holds: two for a double slab, the candles, layers, pickles, eggs, flowers or segments
 * it names, otherwise one. {@link #placedState} drops the states a player never chooses when placing
 * (open, lit, powered, age, waterlogged and the like), so Core gives them their defaults and an open
 * door comes back shut. {@link #twoCell} is a door or tall plant's lower half or a bed's foot. Pure
 * and Bukkit-free.</p>
 */
public final class VillagerRepairItems {
    private static final Set<String> NO_ITEM = Set.of(
        "minecraft:fire", "minecraft:soul_fire", "minecraft:cocoa", "minecraft:end_portal",
        "minecraft:nether_portal", "minecraft:moving_piston", "minecraft:piston_head", "minecraft:bubble_column"
    );
    private static final Map<String, String> WALL_FORMS = Map.of(
        "_wall_torch", "_torch", "_wall_hanging_sign", "_hanging_sign", "_wall_sign", "_sign", "_wall_banner", "_banner",
        "_wall_head", "_head", "_wall_skull", "_skull", "_wall_fan", "_fan"
    );
    private static final Set<String> NOT_CHOSEN = Set.of(
        "open", "lit", "powered", "occupied", "age", "triggered", "extended", "level", "power", "delay", "note", "instrument",
        "waterlogged", "has_book", "has_record", "honey_level", "berries", "moisture", "stage", "distance", "persistent",
        "enabled", "bites", "charges", "inverted", "locked", "short", "signal_fire", "snowy", "unstable", "attached",
        "disarmed", "in_wall", "hatch", "dusted", "cracked", "tilt", "crafting", "has_bottle_0", "has_bottle_1",
        "has_bottle_2", "conditional", "bottom", "drag", "eye", "bloom", "can_summon", "shrieking", "thickness",
        "vertical_direction", "sculk_sensor_phase", "natural", "ominous"
    );
    private static final Map<String, String> COUNTS = Map.of(
        "candles", "candles", "layers", "layers", "pickles", "pickles", "eggs", "eggs", "flower_amount", "flower_amount",
        "segment_amount", "segment_amount"
    );

    private VillagerRepairItems() {
    }

    /**
     * The item that places a recorded block.
     *
     * @param blockData the recorded block data
     * @return its item, or empty when no item places it
     */
    public static Optional<ItemKey> item(final String blockData) {
        String key = VillagerPlanBlocks.key(blockData);
        if (NO_ITEM.contains(key)) {
            return Optional.empty();
        }
        if (VillagerPlanBlocks.DIRT_PATH.equals(key)) {
            return Optional.of(new ItemKey("minecraft:dirt"));
        }
        if ("minecraft:wall_torch".equals(key)) {
            return Optional.of(new ItemKey("minecraft:torch"));
        }
        if ("minecraft:redstone_wire".equals(key)) {
            return Optional.of(new ItemKey("minecraft:redstone"));
        }
        if ("minecraft:tripwire".equals(key)) {
            return Optional.of(new ItemKey("minecraft:string"));
        }
        for (Map.Entry<String, String> form : WALL_FORMS.entrySet()) {
            if (key.endsWith(form.getKey())) {
                key = key.substring(0, key.length() - form.getKey().length()) + form.getValue();
                break;
            }
        }
        return Optional.of(new ItemKey(key));
    }

    /**
     * How many items a recorded state holds.
     *
     * @param blockData the recorded block data
     * @return two for a double slab, the named count of candles, layers and the like, else one
     */
    public static int count(final String blockData) {
        if (VillagerPlanBlocks.key(blockData).endsWith("_slab") && blockData.contains("type=double")) {
            return 2;
        }
        for (String state : states(blockData)) {
            final int equals = state.indexOf('=');
            if (equals > 0 && COUNTS.containsKey(state.substring(0, equals))) {
                return Integer.parseInt(state.substring(equals + 1));
            }
        }
        return 1;
    }

    /**
     * The state to name to Core for a recorded block.
     *
     * @param blockData the recorded block data
     * @return it without the states a player does not choose when placing
     */
    public static String placedState(final String blockData) {
        final String key = VillagerPlanBlocks.key(blockData);
        if (VillagerPlanBlocks.DIRT_PATH.equals(key)) {
            return "minecraft:dirt";
        }
        final StringBuilder kept = new StringBuilder();
        for (String state : states(blockData)) {
            final int equals = state.indexOf('=');
            if (equals > 0 && !NOT_CHOSEN.contains(state.substring(0, equals))) {
                kept.append(kept.isEmpty() ? "" : ",").append(state);
            }
        }
        return kept.isEmpty() ? key : key + "[" + kept + "]";
    }

    /**
     * Reports whether a recorded cell is placed as one of two cells.
     *
     * @param blockData the recorded block data
     * @return true for a door or tall plant's lower half and a bed's foot
     */
    public static boolean twoCell(final String blockData) {
        return blockData.contains("half=lower") || VillagerPlanBlocks.key(blockData).endsWith("_bed") && blockData.contains("part=foot");
    }

    private static String[] states(final String blockData) {
        final int open = blockData.indexOf('[');
        return open < 0 ? new String[0] : blockData.substring(open + 1, blockData.length() - 1).split(",");
    }
}
