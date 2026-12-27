package com.loudsight.syn.core.coord;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * A typed, tolerant view of one plan entry (a row of the plan table). Columns are found by header name; a row shorter than the header
 * (a legacy row written before the tag columns were appended) reads the missing cells as empty, and a cell holding
 * only {@code -} is empty too.
 */
public record EntryRow(int line, String id, String status, String serves, String entryClass, String why, String modules,
        String blockedBy) {

    /** Statuses whose rows still need work and so must be tagged; landed and dropped rows never are. */
    public static final Set<String> LIVE = RowStatus.words().stream()
            .filter(word -> !RowStatus.finished(word)).collect(Collectors.toUnmodifiableSet());

    /** Reads {@code row} of {@code table}. */
    public static EntryRow of(CoordPlan.Table table, CoordPlan.Row row) {
        return new EntryRow(row.line(), cell(table, row, "id"),
                CoordPlanLint.statusWord(cell(table, row, "status")), cell(table, row, "serves"),
                cell(table, row, "class"), cell(table, row, "why"), cell(table, row, "modules"),
                cell(table, row, "blocked-by"));
    }

    private static String cell(CoordPlan.Table table, CoordPlan.Row row, String name) {
        String text = row.cell(table, name).orElse("").strip();
        return "-".equals(text) ? "" : text;
    }

    /** Whether the row still needs work (see {@link #LIVE}). */
    public boolean isLive() {
        return LIVE.contains(status);
    }
}
