package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The typed action of one resident request with its arguments (since Villagers API 2.3); one
 * record per {@link VillagerRequestKind}. Item lines are Core {@link ExchangeLine}s, 1 to
 * {@link #MAX_LINES} per side with no item named twice on one side; Villagers settles every item
 * request through Core's exchange, so Core's {@code exchange_completed} event and
 * {@code TradeService.completed} stay the record of what moved.
 */
public sealed interface VillagerRequestAction {
    /** Most item lines one side of an item request may carry. */
    int MAX_LINES = 9;
    /** Most items one craft-to-order makes: a stack. */
    int MAX_MADE = 64;
    /** Most blocks one placing places (since 3.9). */
    int MAX_PLACED = 8;

    /** @return the kind this action is */
    VillagerRequestKind kind();

    /** Follow the requesting player. */
    record Follow() implements VillagerRequestAction {
        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.FOLLOW;
        }
    }

    /** Stop and stand, facing the requesting player. */
    record Stay() implements VillagerRequestAction {
        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.STAY;
        }
    }

    /** Walk to the requesting player once. */
    record ComeHere() implements VillagerRequestAction {
        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.COME_HERE;
        }
    }

    /**
     * Walk once to a place Villagers resolves. Since 2.12 the resident then waits there for the
     * player, up to two minutes, under a Villagers hold of reason {@code awaiting_player}
     * ({@code docs/consumer-api.md}, "Waiting At A Goal").
     *
     * @param place the place, one of {@link VillagerRequestService#offer}'s
     */
    record GoTo(VillagerRequestPlace place) implements VillagerRequestAction {
        /** Validates the place. */
        public GoTo {
            Objects.requireNonNull(place, "place");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.GO_TO;
        }
    }

    /**
     * Lead the requesting player to a place Villagers resolves (since Villagers API 3.2): the resident walks there and
     * stops while the player is more than twelve blocks behind, goes on once it is within six, and ends the request
     * {@code FAILED} {@code player_left_behind} when it has waited thirty seconds, or {@code player_lost} at once when
     * the player is more than 48 blocks away; arrived, it waits there for the player as a {@link GoTo} does. A place
     * more than twelve blocks above or below its village's height is refused {@code place_out_of_reach}.
     *
     * @param place the place, one of {@link VillagerRequestService#offer}'s
     */
    record Lead(VillagerRequestPlace place) implements VillagerRequestAction {
        /** Validates the place. */
        public Lead {
            Objects.requireNonNull(place, "place");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.LEAD;
        }
    }

    /**
     * Hand the requesting player items the resident carries.
     *
     * @param items what the resident gives
     */
    record Give(List<ExchangeLine> items) implements VillagerRequestAction {
        /** Copies and validates the lines. */
        public Give {
            items = lines(items, "items");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.GIVE;
        }
    }

    /**
     * Take items from the requesting player; needs the player's consent naming exactly these lines.
     *
     * @param items what the player gives
     */
    record Take(List<ExchangeLine> items) implements VillagerRequestAction {
        /** Copies and validates the lines. */
        public Take {
            items = lines(items, "items");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.TAKE;
        }
    }

    /**
     * Swap items with the requesting player in one exchange; needs the player's consent naming
     * exactly {@code playerGives}.
     *
     * @param residentGives what the resident gives
     * @param playerGives what the player gives
     */
    record Trade(List<ExchangeLine> residentGives, List<ExchangeLine> playerGives) implements VillagerRequestAction {
        /** Copies and validates both sides. */
        public Trade {
            residentGives = lines(residentGives, "residentGives");
            playerGives = lines(playerGives, "playerGives");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.TRADE;
        }
    }

    /**
     * Sell the requesting player goods from the resident's village's storage chests (since Villagers API 3.4); needs the
     * player's consent naming exactly {@code playerGives}. Villagers judges it as {@link VillagerRequestService#storeQuote}
     * does: only what the chests spare above what the village keeps, at no less than the price it sets. Accepted, the
     * resident walks to the chests and takes the goods out ({@code fetching_from_store}), then walks to the player and
     * makes one exchange ({@code exchanging}). Ended after it took goods out and before the exchange settled, it ends at
     * once with its end's code; the goods are put back in the chests later, when the resident is free and fed. What the
     * player pays is the resident's.
     *
     * @param storeGives what the village's chests give
     * @param playerGives what the player gives
     */
    record SellFromStore(List<ExchangeLine> storeGives, List<ExchangeLine> playerGives) implements VillagerRequestAction {
        /** Copies and validates both sides. */
        public SellFromStore {
            storeGives = lines(storeGives, "storeGives");
            playerGives = lines(playerGives, "playerGives");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.SELL_FROM_STORE;
        }
    }

    /**
     * Have a crafter make the requesting player an item and sell it (since Villagers API 3.5); needs the player's
     * consent naming exactly {@code playerGives}. Villagers judges it as {@link VillagerRequestService#craftQuote} does.
     * The lines of {@code playerGives} that are raw materials of the item's bill, up to the bill, are handed over first
     * ({@code taking_materials}); the rest of the bill comes from the crafter's own pockets and its village's store
     * ({@code fetching_from_store}); it crafts ({@code crafting}); and the delivery exchange gives {@code made} for the
     * rest of {@code playerGives} ({@code exchanging}). Ended before delivery, it ends at once; the player's materials not
     * used, and the player's floor share of what was made from them on the way, are owed back and handed to the player
     * when it next comes near the resident (as below for a hire), and store goods not used go back to the chests; the
     * item ordered is never owed. Once crafting has begun on the player's materials, the day's
     * end ({@code day_over}) and a call to duty ({@code called_to_duty}) no longer end it: it finishes and delivers
     * unless the player leaves, its {@code maxTicks} runs out, the village is alarmed, or the crafter cannot go on.
     *
     * @param made the item and how many, 1 to {@link #MAX_MADE}
     * @param playerGives what the player gives, materials and payment together
     */
    record CraftToOrder(ExchangeLine made, List<ExchangeLine> playerGives) implements VillagerRequestAction {
        /** Validates both. */
        public CraftToOrder {
            Objects.requireNonNull(made, "made");
            if (made.amount() > MAX_MADE) {
                throw new IllegalArgumentException("made must be 1-" + MAX_MADE + " items.");
            }
            playerGives = lines(playerGives, "playerGives");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.CRAFT_TO_ORDER;
        }
    }

    /**
     * Be hired by the requesting player for the request's {@code maxTicks}, whole minutes up to
     * {@link VillagerRequestService#MAX_HIRE_TICKS} (since Villagers API 3.6); needs the player's consent naming exactly
     * {@code carry} and {@code playerGives} together. Villagers judges it as {@link VillagerRequestService#hireQuote}
     * does. One exchange first takes the pay and what a porter is to carry ({@code taking_pay}); then the resident
     * follows the player ({@code following}) or follows and fights hostile mobs near it ({@code guarding}, as
     * {@link Defend}). Served to its time it ends {@code COMPLETED hire_served}. It also ends when the player leaves
     * ({@code player_lost}), at its night for a resident that is not a guard ({@code day_over}), at the hunger edge
     * ({@code hungry}), on its village's alarm or a call to duty, or beyond twelve blocks of its village's height or 96
     * blocks from the village's centre ({@code out_of_bounds}). Whatever it ended by, what it carries for the player is
     * owed back; and unless the player ended it, so is the unserved share of the pay by the clock, in whole items, the
     * whole pay when no time was served. What is owed stays the player's: the resident never uses, trades or stores it,
     * and hands it back, at most what it carries, when that player next comes within 24 blocks of it or 48 of its village
     * and it is free and fed. A conversation hold that lapses does not end a hire.
     *
     * @param work what the resident is hired to do
     * @param carry what the player hands a porter to carry, handed back at the end; empty for a guard, at most
     *     {@link #MAX_LINES} lines
     * @param playerGives the pay
     */
    record Hire(VillagerHireWork work, List<ExchangeLine> carry, List<ExchangeLine> playerGives) implements VillagerRequestAction {
        /** Validates the work and both lists. */
        public Hire {
            Objects.requireNonNull(work, "work");
            carry = List.copyOf(Objects.requireNonNull(carry, "carry"));
            if (carry.size() > MAX_LINES || work == VillagerHireWork.GUARD && !carry.isEmpty()) {
                throw new IllegalArgumentException("A porter carries at most " + MAX_LINES + " lines and a guard none.");
            }
            playerGives = lines(playerGives, "playerGives");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.HIRE;
        }
    }

    /**
     * Plant one sapling or crop seed for the requesting player on the block it looks at (since Villagers API 3.7); needs
     * the player's consent naming exactly {@code playerGives}. The place is the block the player looked at when
     * {@link VillagerRequestService#plantQuote} was last asked for this player and resident, within the minute before the
     * submission, judged again where it stands ({@code no_place} with none): soil the item grows on, with air above, within twelve blocks of the
     * village's height and 96 blocks of its centre, never a path nor a place the village keeps clear (its buildings,
     * doorways, beds, features, plots and their frames, quarry, pits and wall). When {@code playerGives} is exactly one of
     * {@code item} it is the player's own, handed over first ({@code taking_seed}) and planted for nothing; otherwise its
     * village's store gives it, fetched from the chests ({@code fetching_from_store}) and paid for at the player
     * ({@code exchanging}) at the price a store sale of one would ask. Then it plants ({@code planting}) and ends
     * {@code COMPLETED planted}. Ended unplanted, the player's own item is owed back, and the price unless the player left
     * or cancelled, handed to the player as a hire's are; the village's goes back to the chests.
     *
     * @param item the sapling or seed
     * @param playerGives the player's own item, or the price
     */
    record Plant(ItemKey item, List<ExchangeLine> playerGives) implements VillagerRequestAction {
        /** Validates the item and the lines. */
        public Plant {
            Objects.requireNonNull(item, "item");
            playerGives = lines(playerGives, "playerGives");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.PLANT;
        }
    }

    /**
     * Place blocks the requesting player hands over (since Villagers API 3.9); needs the player's consent naming exactly
     * {@code blocks}. Only the player's own: nothing from the store, and no pay. {@code blocks} is up to
     * {@link #MAX_PLACED} planks, logs, cobblestone, stone, stone bricks, bricks, slabs or fences, or one torch or lantern.
     * The place is fixed when {@link VillagerRequestService#placeQuote} was last asked for this player and resident within
     * the minute before the submission: the first block on top of the block the player looked at, the rest in a straight
     * line from it the way the player faced, each in air on solid ground, within twelve blocks of the village's height and
     * 96 of its centre, on no column the village keeps clear and beside no door; judged again where it stands. It takes
     * the blocks ({@code taking_blocks}), places them one by one ({@code placing}) and ends {@code COMPLETED placed}.
     * Ended before all are placed, the unused ones are owed back and handed to the player as a hire's are.
     *
     * @param blocks the block and how many
     */
    record Place(ExchangeLine blocks) implements VillagerRequestAction {
        /** Validates the line. */
        public Place {
            Objects.requireNonNull(blocks, "blocks");
            if (blocks.amount() > MAX_PLACED) {
                throw new IllegalArgumentException("At most " + MAX_PLACED + " blocks are placed.");
            }
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.PLACE;
        }
    }

    /**
     * Fight one living hostile mob the resident sees now; never a player or a Core actor.
     *
     * @param targetEntityId the mob's Paper entity UUID, as Core's perception reports it
     */
    record Fight(UUID targetEntityId) implements VillagerRequestAction {
        /** Validates the target. */
        public Fight {
            Objects.requireNonNull(targetEntityId, "targetEntityId");
        }

        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.FIGHT;
        }
    }

    /** Follow the requesting player and fight hostile mobs that come near it. */
    record Defend() implements VillagerRequestAction {
        @Override
        public VillagerRequestKind kind() {
            return VillagerRequestKind.DEFEND;
        }
    }

    /**
     * Copies one side's lines and rejects an empty, oversized or repeated list.
     *
     * @param lines the caller's lines
     * @param name component name for the message
     * @return an immutable copy
     */
    private static List<ExchangeLine> lines(final List<ExchangeLine> lines, final String name) {
        final List<ExchangeLine> copy = List.copyOf(Objects.requireNonNull(lines, name));
        if (copy.isEmpty() || copy.size() > MAX_LINES) {
            throw new IllegalArgumentException(name + " must hold 1-" + MAX_LINES + " lines.");
        }
        final Set<ItemKey> items = new HashSet<>();
        for (ExchangeLine line : copy) {
            if (!items.add(line.item())) {
                throw new IllegalArgumentException(name + " names " + line.item().value() + " twice.");
            }
        }
        return copy;
    }
}
