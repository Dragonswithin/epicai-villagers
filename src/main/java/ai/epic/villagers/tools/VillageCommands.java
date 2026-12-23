package ai.epic.villagers.tools;

import ai.epic.villagers.population.VillagerMissingResident;

/**
 * Lists the forms of {@code /epicaivillagers} that change something, with their effect and whether it can be undone, for
 * an assistant that wants to propose one to an operator. Nothing here runs a command. Forms that only read, such as
 * {@code status}, {@code residents}, {@code wishes}, {@code walls} and {@code trader plan}, are left out; the operations of
 * {@link VillageTools} answer most of them. {@code activity-log}, {@code forget} and {@code hostility pardon} are operations
 * as well ({@link ActivityLogChange}, {@link ForgetVillageChange}, {@link PardonPlayerChange}) and stay in the list for an
 * assistant that may only read.
 *
 * <p>{@link ai.epic.villagers.command.VillagerOperatorCommand} owns the syntax: a form added or changed there belongs here
 * in the same change.</p>
 */
final class VillageCommands {
    private static final String ROOT = "/epicaivillagers ";
    private static final String PLAYER_ONLY = " Only for a player in the game.";
    private static final String NO_UNDO = " There is no undo.";

    private VillageCommands() {
    }

    /**
     * Adds every changing form to a catalog.
     *
     * @param catalog the catalog being built
     */
    static void describe(final ToolCatalog.Builder catalog) {
        villages(catalog);
        residents(catalog);
        meetings(catalog);
        settings(catalog);
    }

    private static void villages(final ToolCatalog.Builder catalog) {
        catalog.command(ROOT + "forget <village ID> [fingerprint]", "Removes a village's residents and bars its beds, so that nobody "
                + "lives there again; it changes no block. Without the fingerprint it changes nothing: it shows who would go where and "
                + "prints the fingerprint that the real call needs. Residents travel to the nearest other village as guests. One with "
                + "nowhere to go, a trader away on a trip, and one that is dead or parked or has lost its body are removed with all they "
                + "carry, and their debts to players are dropped. The village's saved records are deleted at the next server start."
                + NO_UNDO)
            .command(ROOT + "forget restore <village ID>", "Lifts the bar from a forgotten village's beds, so that residents may settle there "
                + "again. It brings nobody and no saved record back.")
            .command(ROOT + "plan", "Prints every village's plan, food and open work. As a side effect it also takes the search for a farm "
                + "plot at water a step further, and keeps what it found.")
            .command(ROOT + "dump <village ID>", "Writes a village's saved records to a new file under record-dumps in the plugin's folder, "
                + "player IDs included. The village_records operation reads the same rows without a file.");
    }

    private static void residents(final ToolCatalog.Builder catalog) {
        catalog.command(ROOT + "park", "Stops all work and takes every resident out of the world. The villages stand empty until unpark, also "
                + "over a restart. Not everything comes back then: what players had asked of residents ends, such as an order or a hire, and "
                + "details of goods are lost for good. A carried container comes back empty, an enchanted book without its enchantments and a "
                + "written book without its text. The form park status only reads: it names the goods still kept and the residents still "
                + "missing.")
            .command(ROOT + "unpark", "Puts the parked residents back where they stood, with what EpicAI-Core recorded of their goods. One that "
                + "finds no safe place there stays missing: it keeps its bed and goods and is tried again, at least every "
                + VillagerMissingResident.LONGEST_PAUSE_MINUTES + " minutes while a player is online, and from try "
                + VillagerMissingResident.BED_FROM_TRY + " on, after about an hour, at its own bed as well. The status operation names it.")
            .command(ROOT + "run", "Tries one owed replacement at once, passing over its cooldown and the wait for dawn. A resident that comes "
                + "stays.")
            .command(ROOT + "recover <world> <bedX> <bedY> <bedZ> <profession> <male|female> <schedule> <deceasedName>",
                "Queues a new resident for a bed whose resident died unseen. The bed must stand in a loaded chunk." + NO_UNDO)
            .command(ROOT + "kit <actor ID prefix>", "Gives a resident a guard's raid kit for a test. What it wears and holds is replaced and "
                + "lost." + NO_UNDO)
            .command(ROOT + "unkit <actor ID prefix> <chest x> <chest y> <chest z>", "Deletes what a resident wears and holds, and sends it to put "
                + "one kind of carried kit supply into that chest." + NO_UNDO)
            .command(ROOT + "supply <actor ID prefix> <item_key> <amount>", "Creates items in a resident's inventory for a test." + NO_UNDO)
            .command(ROOT + "melee <actor ID prefix> <on|off>", "Limits a resident to swords for a test; off gives its weapons back.")
            .command(ROOT + "storage <resident name> wish <item_key> [count]", "Makes a resident want an item from its own chest for a test, so "
                + "that it may fetch it. Ends when met, with storage <resident name> wish clear, or at a stop.");
    }

    private static void meetings(final ToolCatalog.Builder catalog) {
        catalog.command(ROOT + "meet <resident> <resident>", "Makes two free residents who stand near each other stop and talk now.")
            .command(ROOT + "meet near [within <seconds>]", "The same for the two free residents nearest the player." + PLAYER_ONLY)
            .command(ROOT + "trade near", "Lets two free residents near the player who agree on a price trade now; the goods change hands."
                + PLAYER_ONLY)
            .command(ROOT + "trade stage|buyer", "Creates what a trade between residents near the player needs: bread for the buyer and, with "
                + "stage, logs for the seller." + NO_UNDO + PLAYER_ONLY)
            .command(ROOT + "trader send [village ID]", "Sends the trader of a village on a trip now; without an ID the village the player "
                + "stands in." + PLAYER_ONLY)
            .command(ROOT + "trader send-as <resident name>", "Sends a named resident on a trader's trip for a test." + PLAYER_ONLY)
            .command(ROOT + "quote <resident name> refuse-next [times]", "Makes a resident's next price quotes to players refuse with a "
                + "counter-offer, for a test. Ends with quote <resident name> clear or at a stop.");
    }

    private static void settings(final ToolCatalog.Builder catalog) {
        catalog.command(ROOT + "hostility pardon <player>", "Clears a player's warnings and hostility in every village." + NO_UNDO)
            .command(ROOT + "activity-log on|off", "Switches the residents' activity lines in the server log, also for the next starts.")
            .command(ROOT + "labels on|off", "Shows or hides residents' name labels for the player who types it." + PLAYER_ONLY)
            .command(ROOT + "return <item ID>", "Gives a player back a lost item that a resident found. Players reach it through the link in the "
                + "resident's message." + PLAYER_ONLY)
            .command(ROOT + "reconcile-load <row> <incoming exchange> <return exchange> apply", "Books an old owed delivery as settled from two "
                + "exchange receipts; no goods move. Without apply it only shows the plan." + NO_UNDO);
    }
}
