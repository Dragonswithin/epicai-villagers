package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Where and what a resident plants for a player (Villagers API 3.7, {@code PLANT}; Minds as director, 2026-11-15: "a
 * resident plants a sapling or seed the player hands over, or one its village spares at your price, at a place the
 * player shows near where they stand, inside the height band, never on a path, plot frame or anything built"). Pure.
 *
 * <p>What ({@link #plantable}): a sapling, or a crop seed ({@link VillagerCropKind#forSeed}). Where ({@link #place}): the
 * block the player is looking at ({@link Pointed}, within {@link #POINT_REACH_BLOCKS} of it), which must be soil for the
 * item ({@link #SAPLING_SOILS}, or farmland for a seed; never a path) with air above, or only what a planting replaces
 * in the game ({@link VillagerPlaceRule#REPLACED}), within twelve blocks of the
 * village's height ({@link VillagerFarmSites#MAX_CLIMB}) and {@link VillagerHireRule#HOME_RANGE_BLOCKS} of its centre,
 * and on no column the village keeps clear of gardens (its buildings, doorways, beds, features, plots and their frames,
 * quarry, pits and wall; {@link VillagerKeepClear#ofGardens}). Whose ({@link #playersOwn}): the player's own when what it
 * gives is exactly one of the item, planted for nothing; otherwise the village's store gives it and what the player gives
 * is its price.</p>
 */
final class VillagerPlantRule {
    /** How far from the player the block it looks at may be. */
    static final int POINT_REACH_BLOCKS = 6;
    /** What a sapling may be planted on. */
    static final Set<String> SAPLING_SOILS = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:podzol", "minecraft:coarse_dirt",
        "minecraft:rooted_dirt", "minecraft:moss_block", "minecraft:mud");
    /** Refusal code of an item that is no sapling or seed. */
    static final String NOT_PLANTABLE = "not_plantable";
    /** Refusal code while the player looks at no block within reach. */
    static final String NO_PLACE = "no_place";
    /** Refusal code of a block the item does not grow on, or one with something above it. */
    static final String PLACE_UNSUITABLE = "place_unsuitable";
    /** Refusal code of a place beyond the height band or the village's range. */
    static final String PLACE_OUT_OF_REACH = "place_out_of_reach";
    /** Refusal code of a place the village keeps clear. */
    static final String PLACE_KEPT_CLEAR = "place_kept_clear";
    /** End code of a planting done. */
    static final String PLANTED = "planted";

    private VillagerPlantRule() {
    }

    /**
     * The block a player is looking at, and what is above it.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockKey the block's key
     * @param aboveKey the key of the block above it
     */
    record Pointed(int x, int y, int z, String blockKey, String aboveKey) {
        /** Validates the keys. */
        Pointed {
            Objects.requireNonNull(blockKey, "blockKey");
            Objects.requireNonNull(aboveKey, "aboveKey");
        }
    }

    /** @return whether a resident plants the item for a player: a sapling or a crop seed */
    static boolean plantable(final ItemKey item) {
        return item.value().endsWith("_sapling") || VillagerCropKind.forSeed(item).isPresent();
    }

    /** @return whether what the player gives is exactly one of the item, its own to be planted */
    static boolean playersOwn(final ItemKey item, final List<ExchangeLine> playerGives) {
        return playerGives.size() == 1 && playerGives.getFirst().item().equals(item) && playerGives.getFirst().amount() == 1;
    }

    /**
     * Judges where the item would be planted.
     *
     * @param item the sapling or seed
     * @param pointed what the player looks at, or empty
     * @param villageY the height of the resident's village's centre
     * @param villageX its centre's x
     * @param villageZ its centre's z
     * @param keptClear the columns the village keeps clear of gardens
     * @return the refusal, or empty when it may be planted there
     */
    static Optional<VillagerRequestPolicy.Refusal> place(
        final ItemKey item, final Optional<Pointed> pointed, final double villageX, final double villageY, final double villageZ,
        final BiPredicate<Integer, Integer> keptClear
    ) {
        if (!plantable(item)) {
            return refuse(ApiOutcome.INVALID, NOT_PLANTABLE, "Only a sapling or a crop seed is planted.");
        }
        if (pointed.isEmpty()) {
            return refuse(ApiOutcome.NOT_FOUND, NO_PLACE, "The player looks at no block within " + POINT_REACH_BLOCKS + " blocks.");
        }
        final Pointed at = pointed.orElseThrow();
        final boolean soil = VillagerCropKind.forSeed(item).isPresent() ? VillagerCropKind.FARMLAND.equals(at.blockKey())
            : SAPLING_SOILS.contains(at.blockKey());
        if (!soil) {
            return refuse(ApiOutcome.CONFLICT, PLACE_UNSUITABLE, "It does not grow on " + at.blockKey() + ".");
        }
        if (!VillagerPlaceRule.REPLACED.contains(at.aboveKey())) {
            return refuse(ApiOutcome.CONFLICT, PLACE_UNSUITABLE, "It would take the place of " + at.aboveKey() + " above the "
                + at.blockKey() + "; a resident plants only into " + VillagerPlaceRule.REPLACED_WORDS + ".");
        }
        if (Math.abs(at.y() + 1 - villageY) > VillagerFarmSites.MAX_CLIMB
            || Math.hypot(at.x() + 0.5D - villageX, at.z() + 0.5D - villageZ) > VillagerHireRule.HOME_RANGE_BLOCKS) {
            return refuse(ApiOutcome.CONFLICT, PLACE_OUT_OF_REACH, "The place lies beyond the village's height band or range.");
        }
        if (keptClear.test(at.x(), at.z())) {
            return refuse(ApiOutcome.CONFLICT, PLACE_KEPT_CLEAR, "The village keeps that place clear.");
        }
        return Optional.empty();
    }

    private static Optional<VillagerRequestPolicy.Refusal> refuse(final ApiOutcome outcome, final String code, final String message) {
        return Optional.of(new VillagerRequestPolicy.Refusal(outcome, code, message));
    }
}
