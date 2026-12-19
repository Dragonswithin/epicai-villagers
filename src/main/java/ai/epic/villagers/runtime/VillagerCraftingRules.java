package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.role.VillagerWorkTool;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * The rules of village crafting that need no state: who crafts for a village and what may be made or ordered.
 * {@link VillagerCrafting} applies them to its orders; the smelter, the quarry, the farm coordinator and the
 * village descriptions ask them who a village's crafter is.
 *
 * <p>Who: a resident of one of the {@link #CRAFTER_ROLES}; in a village with no carpenter, blacksmith or stone
 * mason, one civilian as its stand-in ({@link #standInCrafter}); and for bread, in a village without a
 * {@link #BAKER_ROLE}, whoever farms for it ({@link #bakingFarmer}). What: a stand-in makes only
 * {@link #basic} things; a wish is {@link #orderable} by its kind and purpose; a farmer's need for a
 * {@link #hoe} comes before every other order and a miner's for a {@link #pickaxe} next; and a wish one made item fills is {@link #handedOver}.
 * A tool, weapon or light a crafter carries to no purpose is its {@link #idleGear}.</p>
 *
 * <p>Pure functions over a resident capture and wishes; no Core call, no state, any thread.</p>
 */
final class VillagerCraftingRules {
    /** Roles that craft for their village. */
    public static final Set<String> CRAFTER_ROLES = Set.of("carpenter", "blacksmith", "stone_mason", "baker");
    /** The crafter role that bakes the village's food, and makes nothing else. */
    static final String BAKER_ROLE = "baker";
    /** Purposes of a guard's wants a crafter of a crafting role takes. */
    static final Set<VillagerWishPurpose> GUARD_GEAR =
        Set.of(VillagerWishPurpose.WEAPON, VillagerWishPurpose.AMMUNITION, VillagerWishPurpose.ARMOR);

    private VillagerCraftingRules() {
    }

    /** Whether a wish is a need for a hoe, which a village's tilling, and so its food, waits on. */
    static boolean hoe(final VillagerWish wish) {
        return wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.TOOL
            && wish.accepted().stream().anyMatch(item -> item.value().endsWith("_hoe"));
    }

    /** Whether a wish is a need for a pickaxe, which every stone the village gets waits on. */
    static boolean pickaxe(final VillagerWish wish) {
        return wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.TOOL
            && wish.accepted().stream().anyMatch(item -> item.value().endsWith("_pickaxe"));
    }

    /**
     * Whether a crafter may take an order for a wish.
     *
     * @param wish the wish
     * @param villageHasStone whether the village holds cobblestone, which a stone upgrade is made of
     * @param standIn whether the crafter is a stand-in, which makes no guard gear
     */
    static boolean orderable(final VillagerWish wish, final boolean villageHasStone, final boolean standIn) {
        final boolean stoneUpgrade = wish.accepted().stream().allMatch(item -> item.value().startsWith("minecraft:stone_"));
        if (VillagerNeedsPolicy.doorBlocks(wish)) {
            // The planks residents shut their doors with, which a stand-in makes too.
            return true;
        }
        if (wish.kind() == VillagerWishKind.WANT) {
            // Pit workers can dig by hand, so their first shovel is a WANT rather than a NEED.
            // The accepted list spans materials; it is not an all-stone upgrade.
            if (wish.purpose() == VillagerWishPurpose.TOOL && !wish.accepted().isEmpty()
                && wish.accepted().stream().allMatch(VillagerDirtPit.SHOVELS::contains)) {
                return true;
            }
            // A saddle for a horse the village tamed, which a crafter of a crafting role makes once no need is left
            // ("A crafter, from spare stock"; VillagerHorseSaddling).
            if (wish.purpose() == VillagerWishPurpose.TOOL && wish.accepted().equals(java.util.List.of(VillagerHorseSaddling.SADDLE))) {
                return !standIn;
            }
            // A guard's shield, bow or crossbow, arrows and armour, which a crafter of a crafting role
            // makes (guards arm themselves from what their village makes before a raid).
            final boolean copperAlternative = copperUpgrade(wish);
            if (stoneUpgrade || copperAlternative) {
                return (villageHasStone || copperAlternative)
                    && (wish.purpose() == VillagerWishPurpose.TOOL || wish.purpose() == VillagerWishPurpose.WEAPON);
            }
            return !standIn && GUARD_GEAR.contains(wish.purpose());
        }
        return handedOver(wish.purpose()) || wish.purpose() == VillagerWishPurpose.BUILDING || wish.purpose() == VillagerWishPurpose.FOOD;
    }

    /** Whether the selected upgrade can use the village's stone supply. */
    static boolean hasUpgradeMaterial(final VillagerWish wish, final ItemKey target, final boolean villageHasStone) {
        return villageHasStone || wish.kind() != VillagerWishKind.WANT
            || !copperUpgrade(wish) || !target.equals(wish.preferred());
    }

    /** Whether the wish accepts the matched stone and copper versions of one tool or weapon. */
    static boolean copperUpgrade(final VillagerWish wish) {
        final ItemKey preferred = wish.preferred();
        return wish.kind() == VillagerWishKind.WANT
            && (wish.purpose() == VillagerWishPurpose.TOOL || wish.purpose() == VillagerWishPurpose.WEAPON)
            && preferred.value().startsWith("minecraft:stone_")
            && wish.accepted().equals(java.util.List.of(preferred,
                new ItemKey(preferred.value().replace("minecraft:stone_", "minecraft:copper_"))));
    }

    /**
     * Whether a resident crafts its village's tools, weapons, ladders and other things in a village
     * with no carpenter, blacksmith or stone mason: the civilian other than a crop farmer with the
     * lowest actor id, as a player crafts for itself (live 2026-10-28: a village repopulated with a
     * forester, a miner, a farmer and three guards could make no ladder, sword or tool, and its bare
     * guards died to a zombie siege).
     */
    static boolean standInCrafter(final VillagerResidentView view, final VillagerResidentCapture capture) {
        if (VillagerRolePolicyCatalog.isGuardRole(view.professionId())
            || VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())
            || CRAFTER_ROLES.contains(view.professionId())) {
            return false;
        }
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()))
            .toList();
        if (village.stream().anyMatch(other -> CRAFTER_ROLES.contains(other.professionId()) && !BAKER_ROLE.equals(other.professionId()))) {
            return false;
        }
        return village.stream()
            .filter(other -> !VillagerRolePolicyCatalog.isGuardRole(other.professionId())
                && !VillagerRolePolicyCatalog.isCropFarmerRole(other.professionId())
                && !CRAFTER_ROLES.contains(other.professionId()))
            .map(other -> other.actorId().toString())
            .min(Comparator.naturalOrder())
            .map(first -> first.equals(view.actorId().toString()))
            .orElse(false);
    }

    /**
     * Whether a resident stands in for its village's hoe while every crafter of a crafting role there is at the edge of
     * starving (Minds, 2026-11-13: one crafter at the edge does no work, so its farmer's hoe and with it the village's way
     * back to food waited on nobody). Only a resident not at the edge itself, neither a guard nor a crafter; of those, one
     * who does not farm comes first, then the lowest actor id. It takes a hoe order and nothing else, of what a stand-in may
     * make ({@link #basic}); a village with no crafter of a crafting role at all has its {@link #standInCrafter} instead.
     *
     * @param view a resident
     * @param capture the residents now
     * @param atTheEdge whether a resident is at the edge of starving
     * @return whether it is its village's stand-in for the hoe now
     */
    static boolean edgeHoeStandIn(
        final VillagerResidentView view, final VillagerResidentCapture capture, final java.util.function.Predicate<ActorId> atTheEdge
    ) {
        if (VillagerRolePolicyCatalog.isGuardRole(view.professionId()) || CRAFTER_ROLES.contains(view.professionId())
            || atTheEdge.test(view.actorId())) {
            return false;
        }
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()))
            .toList();
        final List<VillagerResidentView> crafters = village.stream()
            .filter(other -> CRAFTER_ROLES.contains(other.professionId()) && !BAKER_ROLE.equals(other.professionId()))
            .toList();
        if (crafters.isEmpty() || !crafters.stream().allMatch(other -> atTheEdge.test(other.actorId()))) {
            return false;
        }
        return village.stream()
            .filter(other -> !VillagerRolePolicyCatalog.isGuardRole(other.professionId()) && !CRAFTER_ROLES.contains(other.professionId())
                && !atTheEdge.test(other.actorId()))
            .min(Comparator.comparing((VillagerResidentView other) -> VillagerRolePolicyCatalog.isCropFarmerRole(other.professionId()))
                .thenComparing(other -> other.actorId().toString()))
            .map(first -> first.actorId().equals(view.actorId()))
            .orElse(false);
    }

    /**
     * Whether a stand-in crafter may make an item: wooden, stone and copper tools and weapons and other basic
     * things (ladders, torches, sticks, planks, tables, chests, furnaces, doors, fences, gates,
     * stairs and slabs), and the one thing of iron, a bucket, from ingots it smelts itself
     * ({@code VillagerSmelting.STAND_IN_OUTPUTS}; "get them crafting buckets they will
     * need to mine iron and smelt it to do that"). Anything else more advanced, such as an iron tool,
     * a shield, a bow or crossbow, or armour, takes a villager of a crafting role.
     */
    static boolean basic(final ItemKey item) {
        final String name = item.value().startsWith("minecraft:") ? item.value().substring("minecraft:".length()) : item.value();
        return name.startsWith("wooden_") || name.startsWith("stone_") || name.endsWith("_planks") || name.endsWith("_door")
            || Set.of("copper_pickaxe", "copper_axe", "copper_hoe", "copper_shovel", "copper_sword").contains(name)
            || name.endsWith("_fence") || name.endsWith("_fence_gate") || name.endsWith("_stairs") || name.endsWith("_slab")
            || Set.of("ladder", "torch", "stick", "crafting_table", "chest", "furnace", "bucket").contains(name);
    }

    /**
     * Whether a crop farmer, or a village's stand-in farmer ({@code VillagerFarmWorkCoordinator#farms}),
     * bakes its village's bread: in a village without a baker it bakes from its own wheat, as a
     * player would (live 2026-10-27: five of seven villages had no baker, so no bread, and residents
     * starved).
     */
    static boolean bakingFarmer(final VillagerResidentView view, final VillagerResidentCapture capture) {
        return VillagerFarmWorkCoordinator.farms(view, capture)
            && capture.residents().stream().noneMatch(other -> other.villageKey().equals(view.villageKey())
                && BAKER_ROLE.equals(other.professionId()));
    }

    /**
     * Whether a resident bakes its village's bread without being a baker: its baking farmer ({@link #bakingFarmer}), or,
     * in a village with no baker, the resident standing in for a farmer held at the edge of starving.
     *
     * @param view the resident
     * @param capture the resident capture
     * @param standInBakers the residents baking in place of a farmer at the edge
     * @return whether it bakes as a farmer does
     */
    static boolean bakesAsFarmer(
        final VillagerResidentView view, final VillagerResidentCapture capture, final java.util.Set<ai.epic.core.api.actor.ActorId> standInBakers
    ) {
        return bakingFarmer(view, capture) || standInBakers.contains(view.actorId())
            && capture.residents().stream().noneMatch(other -> other.villageKey().equals(view.villageKey())
                && BAKER_ROLE.equals(other.professionId()));
    }

    /**
     * Whether a resident crafts only as its village's stand-in for the hoe, being no crafter, baker, stand-in crafter
     * otherwise ({@link #edgeHoeStandIn}).
     *
     * @param view the resident
     * @param capture the resident capture
     * @param standInBakers the residents baking in place of a farmer at the edge
     * @param atTheEdge whether a resident is at the edge of starving
     * @return whether it makes the village's hoe and nothing else
     */
    static boolean hoeOnly(
        final VillagerResidentView view, final VillagerResidentCapture capture, final java.util.Set<ai.epic.core.api.actor.ActorId> standInBakers,
        final java.util.function.Predicate<ai.epic.core.api.actor.ActorId> atTheEdge
    ) {
        return !CRAFTER_ROLES.contains(view.professionId()) && !bakesAsFarmer(view, capture, standInBakers)
            && !standInCrafter(view, capture) && edgeHoeStandIn(view, capture, atTheEdge);
    }

    /**
     * A tool, weapon or light a crafter carries and has no use for (Minds, 2026-11-13; live, a hoe lay in the pockets
     * of a Hollowmead crafter while the village's food line read "lacks first: a hoe": made before made things were
     * stored, or its making forgotten in a restart, it was never handed over and never ordered again). It has no use
     * for an item its role spares ({@link VillagerNeedsPolicy#spare}), unless the item is a hoe and it farms for
     * its village, or a pickaxe or a light and it mines for it, by role or as the stand-in.
     *
     * @param view a crafter
     * @param capture the resident capture
     * @param carried what it carries
     * @return the first such item by key, empty when it carries none
     */
    static java.util.Optional<ItemKey> idleGear(
        final VillagerResidentView view, final VillagerResidentCapture capture, final java.util.Map<ItemKey, Integer> carried
    ) {
        final boolean farms = VillagerFarmWorkCoordinator.farms(view, capture);
        final boolean mines = "miner".equals(view.professionId()) || VillagerQuarry.standInMiner(view, capture);
        return carried.entrySet().stream().filter(entry -> entry.getValue() > 0).map(java.util.Map.Entry::getKey)
            .filter(item -> java.util.Arrays.stream(VillagerWorkTool.values()).anyMatch(tool -> tool.matches(item))
                || VillagerGuardKit.CARRIED_WEAPONS.contains(item) || VillagerGuardKit.LIGHTS.contains(item))
            .filter(item -> !(farms && VillagerWorkTool.HOE.matches(item))
                && !(mines && (VillagerWorkTool.PICKAXE.matches(item) || VillagerGuardKit.LIGHTS.contains(item))))
            .filter(item -> VillagerNeedsPolicy.spare(view.professionId(), carried, item) > 0)
            .min(Comparator.comparing(ItemKey::value));
    }

    /** Whether one made item fills the wish, so a receiver or crafter that carries one needs no order. */
    static boolean handedOver(final VillagerWishPurpose purpose) {
        return purpose == VillagerWishPurpose.TOOL || purpose == VillagerWishPurpose.WEAPON || purpose == VillagerWishPurpose.LIGHT
            || purpose == VillagerWishPurpose.ARMOR;
    }
}
