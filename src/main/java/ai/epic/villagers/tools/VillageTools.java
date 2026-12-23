package ai.epic.villagers.tools;

import ai.epic.villagers.storage.VillagerVillageRecords;
import java.util.List;

/**
 * The AI tools of EpicAI Villagers: what an assistant may ask the running plugin about its villages, their residents and
 * the replacements owed, the three things it may change ({@link ActivityLogChange}, and for good
 * {@link ForgetVillageChange} and {@link PardonPlayerChange}), and which commands change something ({@link VillageCommands}).
 *
 * <p>Every operation asks the owner the matching command asks ({@link VillageToolOwners}), so both say the same. The live
 * ones run on the server thread as short lookups; {@code village_records} reads the database file on a thread of its own.
 * No operation gives a resident an item or places it anywhere, loads a chunk or tells a player anything, and the reads
 * leave no trace. The residents of a forgotten village set out for another by themselves, or are removed with what they
 * carry. {@link VillageToolStartup} serves the catalog through {@link ToolSocket} while the plugin is enabled, as far as
 * {@link ToolAccess} allows. Answers hold resident and village positions, and records, debts and hostility name players, so
 * they are for the server's owner.</p>
 */
final class VillageTools {
    private static final String SUMMARY = "The villages of this server's EpicAI Villagers: who lives there, what each resident does and why "
        + "one waits, stores, food, alarms, open work and replacements owed. Start with status.";
    private static final ToolCatalog.Field VILLAGE = ToolCatalog.Field.text("village",
        "The village's ID or its name, as the villages operation gives them.");
    private static final ToolCatalog.Field SOME_VILLAGE = ToolCatalog.Field.optionalText("village",
        "Only the residents of this village, by ID or name. Without it the residents of every village.");
    private static final ToolCatalog.Field ROLE = ToolCatalog.Field.optionalText("role",
        "Only residents of this role, such as farmer or guard. Without it every role.");

    private VillageTools() {
    }

    /**
     * Builds the catalog. Nothing is read until an operation is asked for.
     *
     * @param owners the owners the operations ask
     * @return the catalog
     */
    static ToolCatalog catalog(final VillageToolOwners owners) {
        final VillageAnswers villages = new VillageAnswers(owners);
        final ReplacementAnswers replacements = new ReplacementAnswers(owners);
        final ResidentAnswers residents = new ResidentAnswers(owners, replacements);
        final RecordAnswers records = new RecordAnswers(new VillagerVillageRecords(owners.database()));
        final ToolCatalog.Builder catalog = ToolCatalog.of("EpicAI-Villagers", owners.pluginVersion(), SUMMARY)
            .read("status", "Plugin status",
                "The plugin's version, the EpicAI-Core API found and required, whether its database answers, whether residents are directed "
                    + "now and why not, and counts of villages, residents, alarms and replacements owed. Names whom an unpark could not bring "
                    + "back yet, under missingSinceUnpark, with why, and when and where the next try comes. Ask this first.",
                ToolCatalog.Lane.SERVER, List.of(), input -> StatusAnswer.of(owners))
            .read("villages", "Villages",
                "Lists the villages by ID: name, world, the middle of its beds, population, replacements owed, alarm, and whether it is awake "
                    + "or why not. Holds positions, which are for the server's owner.",
                ToolCatalog.Lane.SERVER, List.of(Paging.LIMIT, Paging.OFFSET), villages::list)
            .read("village", "One village",
                "One village in detail: residents by role and time of day, beds that are gone, what its loaded chests hold, food and fields, "
                    + "alarm, and open work on buildings, ground, farm plots, pits, wall and tools. Names what could not be read, such as chests "
                    + "in unloaded chunks. Holds positions, which are for the server's owner.",
                ToolCatalog.Lane.SERVER, List.of(VILLAGE), villages::one)
            .read("residents", "Residents",
                "Lists residents with role, village, what each does now and which task has it, and marks those who are dead or missing. The "
                    + "resident operation says more about one.",
                ToolCatalog.Lane.SERVER, List.of(SOME_VILLAGE, ROLE, Paging.LIMIT, Paging.OFFSET), residents::list)
            .read("resident", "One resident",
                "One resident in detail: role, bed, body, current activity and task, plans, food, wants, what it carries, and why it waits, each "
                    + "reason with the rule, the value seen and what would satisfy it. What it carries for a player or a store is named under "
                    + "setAside, and its wants do not count that. A dead one comes with the replacement owed for it, and one an unpark could "
                    + "not bring back with its tries. Holds positions, which are for the server's owner.",
                ToolCatalog.Lane.SERVER,
                List.of(ToolCatalog.Field.text("resident", "Its name, its ID as the residents operation gives it, or its actor ID.")), residents::one)
            .read("replacements", "Replacements owed",
                "Lists the residents who died, or whose body was lost, and whose replacement has not come yet: who will come, where, and the "
                    + "rule that holds each. Holds positions, which are for the server's owner.",
                ToolCatalog.Lane.SERVER, List.of(Paging.LIMIT, Paging.OFFSET), replacements::list)
            .read("village_records", "Saved records of a village",
                "What the plugin's database holds for one village, as the dump command writes it: the number of rows by table, or with table the "
                    + "rows of that one. For questions the live operations leave open. Rows can hold player IDs, which are for the server's owner.",
                ToolCatalog.Lane.WORKER,
                List.of(ToolCatalog.Field.text("village", "The village's exact ID. Its name is not enough here."),
                    ToolCatalog.Field.optionalText("table", "Gives the rows of this table. Without it only the row counts by table."),
                    Paging.LIMIT, Paging.OFFSET), records::read)
            .change("set_activity_log", "Residents' activity lines",
                "Switches the residents' activity lines in the server log on or off, now and for the next server starts, as the command "
                    + "activity-log does. They say what each resident starts, finishes, waits for or is refused, for a question that the "
                    + "resident operation leaves open. There can be many a minute, so switch them off again afterwards. Only the server "
                    + "log shows them; status says whether they are on, under runtime.activityLog.",
                List.of(ToolCatalog.Field.flag("on", "true writes the lines, false stops them.").mandatory()),
                new ActivityLogChange(owners.activityLog())::plan)
            .change("forget_village", "Forget a village",
                "Gives a village up for good, as the command forget does with its fingerprint: the residents leave for the nearest other "
                    + "village or are removed, the beds take nobody any more, and the saved records go at the next server start. No block "
                    + "changes. The plan counts everyone and what the removed owe players, and lists up to " + ForgetVillageChange.LISTED
                    + " of each, those removed for good first, with why they are removed or where they go; notListed says which read has the "
                    + "rest. What the removed carry is lost too; it changes while they work, so ask the resident operation. Afterwards status counts "
                    + "those still on the road and lists the village under forgottenVillages. An operator can save the village's records first "
                    + "with the command dump. Holds player names and IDs, which are for the server's owner.",
                List.of(ToolCatalog.Field.text("village", "The village's exact ID, as the villages operation gives it. Its name is not enough "
                    + "here.")),
                new ForgetVillageChange(owners)::plan)
            .change("pardon_player", "Pardon a player",
                "Clears every warning and hostility that the villages hold against a player, as the command hostility pardon does. The plan "
                    + "names each village with what the player did there. Times are ticks of the village's world. Holds a player's name and "
                    + "ID, which are for the server's owner.",
                List.of(ToolCatalog.Field.text("player", "The player's name as this server last saw it, or their UUID.")),
                new PardonPlayerChange(owners)::plan);
        VillageCommands.describe(catalog);
        return catalog.build();
    }
}
