package ai.epic.villagers.tools;

import ai.epic.villagers.storage.VillagerVillageRecords;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Answers the {@code village_records} operation of the AI tools: what is saved of a village, the rows
 * {@code /epicaivillagers dump} would write to a file. {@link VillagerVillageRecords} reads them for both; here no file is
 * written, a binary value is given by its size and a long text by its start.
 *
 * <p>For the worker lane: each call reads a snapshot of its own from the database file and touches no live state, so a
 * village is known here by its ID alone.</p>
 */
final class RecordAnswers {
    private final VillagerVillageRecords records;

    /** @param records reads a village's saved rows */
    RecordAnswers(final VillagerVillageRecords records) {
        this.records = records;
    }

    /**
     * @param input {@code village}, an optional {@code table}, {@code limit} and {@code offset}
     * @return the village's row counts, and a page of one table's rows when one is named
     * @throws ToolFailure when nothing is saved under that ID, or the table holds nothing that can be told apart by village
     * @throws IOException when the snapshot cannot be read
     */
    Map<String, Object> read(final ToolCatalog.Input input) throws ToolFailure, IOException {
        final String village = input.text("village");
        final String table = input.text("table");
        final VillagerVillageRecords.Records found = this.records.read(village, Optional.ofNullable(table), input.integer("offset"),
            input.integer("limit"));
        if (!found.known()) {
            throw new ToolFailure(ToolFailure.Code.NOT_FOUND,
                "Nothing is saved under that exact village ID. The villages operation lists the IDs.");
        }
        if (table == null) {
            final Map<String, Object> counts = new LinkedHashMap<>();
            found.counts().forEach((name, rows) -> {
                if (rows > 0) {
                    counts.put(name, rows);
                }
            });
            return ToolJson.object("villageId", village, "rowsByTable", counts,
                "emptyTables", found.counts().entrySet().stream().filter(entry -> entry.getValue() == 0).map(Map.Entry::getKey).toList(),
                "notToldApartByVillage", found.unscoped());
        }
        final Integer total = found.counts().get(table);
        if (total == null) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, found.unscoped().contains(table)
                ? "The rows of " + table + " do not say which village they are of, so they cannot be given for one."
                : "No table is called " + table + ". Tables: " + String.join(", ", found.counts().keySet()));
        }
        final Map<String, Object> page = Paging.of("rows", found.rows().stream().map(RecordAnswers::row).toList(), total, input);
        page.put("villageId", village);
        page.put("table", table);
        return page;
    }

    private static Map<String, Object> row(final Map<String, Object> values) {
        final Map<String, Object> row = new LinkedHashMap<>();
        values.forEach((column, value) -> row.put(column, switch (value) {
            case VillagerVillageRecords.Binary binary -> ToolJson.object("binaryBytes", binary.bytes());
            case VillagerVillageRecords.LongText text -> ToolJson.object("textStart", text.start(), "characters", text.characters());
            case null, default -> value;
        }));
        return row;
    }
}
