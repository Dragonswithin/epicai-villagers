package ai.epic.villagers.tools;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * One page of a list, the same way in every operation that gives one: the {@code limit} and {@code offset} inputs, and an
 * answer with the rows, {@code total} and, when more follow, {@code nextOffset}. Only the rows of the page are built, so
 * that a costly read behind a row runs for those alone. Stateless.
 */
final class Paging {
    static final int DEFAULT_LIMIT = 25;
    static final int MAX_LIMIT = 100;
    private static final int MAX_OFFSET = 1_000_000;

    /** How many rows to give at most. */
    static final ToolCatalog.Field LIMIT = ToolCatalog.Field.integer("limit", "How many to list at most.", 1, MAX_LIMIT, DEFAULT_LIMIT);
    /** How many rows to pass over. */
    static final ToolCatalog.Field OFFSET = ToolCatalog.Field.integer("offset",
        "How many to pass over: the nextOffset of the answer before.", 0, MAX_OFFSET, 0);

    private Paging() {
    }

    /**
     * Cuts a whole list to the asked page.
     *
     * @param name what the rows are called in the answer
     * @param all every row there is, in a stable order
     * @param input the call's {@code limit} and {@code offset}
     * @param row builds one row's answer
     * @param <T> what a row is built from
     * @return the page, to add to
     */
    static <T> Map<String, Object> page(
        final String name, final List<T> all, final ToolCatalog.Input input, final Function<T, Map<String, Object>> row
    ) {
        return of(name, all.stream().skip(input.integer("offset")).limit(input.integer("limit")).map(row).toList(), all.size(), input);
    }

    /**
     * Names a page that was read as one.
     *
     * @param name what the rows are called in the answer
     * @param rows the rows of the page
     * @param total how many there are in all
     * @param input the call's {@code limit} and {@code offset}
     * @return the page, to add to
     */
    static Map<String, Object> of(final String name, final List<Map<String, Object>> rows, final int total, final ToolCatalog.Input input) {
        final Map<String, Object> page = ToolJson.object("total", total);
        final int next = input.integer("offset") + rows.size();
        if (!rows.isEmpty() && next < total) {
            page.put("nextOffset", next);
        }
        page.put(name, rows);
        return page;
    }
}
