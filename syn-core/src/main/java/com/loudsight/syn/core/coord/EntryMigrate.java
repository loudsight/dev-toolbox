package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Converts a legacy 12-column entries table into a pointer table plus one entry file per row
 * ({@code coord-migrate-entries}). The routing cells (id, status, class, serves, modules, blocked-by, sha) stay in the
 * row, the title cell is the first {@value #TITLE_CHARS} characters of the goal (D-PTR-TITLE), and goal, verify, next
 * action, why and tree move whole into {@code entries/<ID>.md}, so every dropped cell is recoverable. Only the table's
 * header, separator and row lines change; every other byte is kept. A table that already has an {@code entry} column
 * is already migrated. Pure: the plan comes in as a value, the entry files go out as values.
 */
public final class EntryMigrate {

    /** The pointer table's columns, in order. */
    public static final List<String> POINTER_HEADER = List.of("id", "status", "class", "serves", "modules",
            "blocked-by", "sha", "title", "entry");
    /** Characters of the goal a row's title cell keeps. */
    public static final int TITLE_CHARS = 60;

    private static final List<String> ROUTING = List.of("id", "status", "class", "serves", "modules", "blocked-by", "sha");
    private static final Set<String> MOVED = Set.of("goal", "verify", "next action", "why", "tree");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /** One entry file to create: its cell (relative to the plan's directory) and its text. */
    public record File(String cell, String content) {
    }

    /** The migrated plan text, the entry files, and the header and row lines as they change. */
    public record Outcome(boolean migrated, String content, List<File> files, String diff) {

        public Outcome {
            files = List.copyOf(files);
        }

        @Override
        public List<File> files() {
            return List.copyOf(files);
        }
    }

    private EntryMigrate() {
    }

    /** The plan with its table migrated, refused (naming the fix) when it cannot be done without loss. */
    public static Outcome migrate(CoordPlan plan) {
        CoordPlan.Table table = plan.table().orElseThrow(() -> new CoordRowClose.Refusal("the plan has no entries table"));
        if (table.column("entry") >= 0) {
            return new Outcome(false, plan.render(), List.of(), "");
        }
        refuseUnknownShape(table);
        Set<String> seen = new HashSet<>();
        List<String> raw = CoordPlan.split(plan.render());
        List<File> files = new ArrayList<>();
        StringBuilder diff = new StringBuilder("--- plan\n+++ plan\n");
        List<List<String>> expected = new ArrayList<>();
        replace(raw, table.headerLine(), pointerLine(POINTER_HEADER), diff);
        replace(raw, table.headerLine() + 1, pointerLine(POINTER_HEADER.stream().map(c -> "---").toList()), diff);
        for (CoordPlan.Row row : table.rows()) {
            String id = value(table, row, "id");
            if (!ID.matcher(id).matches() || !seen.add(id)) {
                throw new CoordRowClose.Refusal("line " + row.line() + ": the id '" + id + "' is empty, not letters, "
                        + "digits, '.', '_' or '-', or used twice; fix it before migrating");
            }
            List<String> cells = pointerCells(table, row, id);
            expected.add(cells);
            replace(raw, row.line(), pointerLine(cells), diff);
            files.add(new File(EntryFiles.cell(id), entryText(table, row, id)));
        }
        String content = String.join("", raw);
        verify(plan, content, table, expected);
        return new Outcome(true, content, files, diff.toString());
    }

    private static void refuseUnknownShape(CoordPlan.Table table) {
        List<String> missing = new ArrayList<>();
        for (String column : List.of("id", "goal")) {
            if (table.column(column) < 0) {
                missing.add(column);
            }
        }
        if (!missing.isEmpty()) {
            throw new CoordRowClose.Refusal("the entries table header (line " + table.headerLine() + ") lacks "
                    + String.join(", ", missing) + "; it is not the legacy shape");
        }
        for (String column : table.header()) {
            if (!ROUTING.contains(column) && !MOVED.contains(column)) {
                throw new CoordRowClose.Refusal("the entries table has a column '" + column + "' that has no home in "
                        + "a pointer row or an entry file; nothing would recover it, so nothing is migrated");
            }
        }
    }

    private static List<String> pointerCells(CoordPlan.Table table, CoordPlan.Row row, String id) {
        List<String> cells = new ArrayList<>();
        for (String column : ROUTING) {
            cells.add(cell(table, row, column));
        }
        cells.add(title(unescape(value(table, row, "goal"))));
        cells.add(EntryFiles.cell(id));
        return cells;
    }

    /** The entry file: Goal, Verify, Next action, Why as a new entry gets them, then Tree when the row had one. */
    private static String entryText(CoordPlan.Table table, CoordPlan.Row row, String id) {
        String text = EntryFiles.render(id, unescape(value(table, row, "goal")), unescape(value(table, row, "verify")),
                unescape(value(table, row, "next action")), unescape(value(table, row, "why")));
        String tree = unescape(value(table, row, "tree"));
        return tree.isEmpty() ? text : text + "\n## Tree\n\n" + tree + "\n";
    }

    /** The first {@value #TITLE_CHARS} characters of {@code goal}, as one safe table cell. */
    static String title(String goal) {
        return EntryAdd.escape(titleText(goal));
    }

    /** The unescaped title text: the first {@value #TITLE_CHARS} characters of {@code goal}. */
    static String titleText(String goal) {
        String flat = goal.strip();
        int end = flat.offsetByCodePoints(0, Math.min(TITLE_CHARS, flat.codePointCount(0, flat.length())));
        String cut = flat.substring(0, end).strip();
        if (cut.chars().filter(c -> c == '`').count() % 2 != 0) {
            cut = cut.replace("`", "");
        }
        return cut;
    }

    /** The cell as the row has it ({@code -} when empty or the row is short). */
    private static String cell(CoordPlan.Table table, CoordPlan.Row row, String column) {
        String text = value(table, row, column);
        return text.isEmpty() ? "-" : text;
    }

    /** The cell text, empty when absent or {@code -}; still escaped as in the row. */
    private static String value(CoordPlan.Table table, CoordPlan.Row row, String column) {
        String text = row.cell(table, column).orElse("").strip();
        return "-".equals(text) ? "" : text;
    }

    private static String unescape(String text) {
        return text.replace("\\|", "|");
    }

    private static String pointerLine(List<String> cells) {
        return "| " + String.join(" | ", cells) + " |";
    }

    private static void replace(List<String> raw, int line, String text, StringBuilder diff) {
        String old = raw.get(line - 1);
        String terminator = old.endsWith("\r\n") ? "\r\n" : old.endsWith("\n") ? "\n" : "";
        String oldText = old.substring(0, old.length() - terminator.length());
        raw.set(line - 1, text + terminator);
        diff.append("@@ line ").append(line).append(" @@\n-").append(oldText).append("\n+").append(text).append('\n');
    }

    private static boolean tableMatches(CoordPlan.Table edited, CoordPlan.Table table, List<List<String>> expected) {
        boolean same = edited.headerLine() == table.headerLine() && edited.header().equals(POINTER_HEADER)
                && edited.rows().size() == expected.size();
        for (int i = 0; same && i < expected.size(); i++) {
            same = edited.rows().get(i).cells().equals(expected.get(i))
                    && edited.rows().get(i).line() == table.rows().get(i).line();
        }
        return same;
    }

    /** Re-parses the result: same line count, header and cells as built, every other line byte for byte. */
    private static void verify(CoordPlan before, String content, CoordPlan.Table table, List<List<String>> expected) {
        CoordPlan after = CoordPlan.parse(content);
        boolean same = after.table().map(edited -> tableMatches(edited, table, expected)).orElse(false);
        List<String> old = before.lines();
        List<String> now = after.lines();
        int tableEnd = table.rows().isEmpty() ? table.headerLine() + 1 : table.rows().getLast().line();
        same = same && old.size() == now.size();
        for (int i = 0; same && i < old.size(); i++) {
            boolean inTable = i + 1 >= table.headerLine() && i + 1 <= tableEnd;
            same = inTable || old.get(i).equals(now.get(i));
        }
        if (!same) {
            throw new CoordRowClose.Refusal("the migrated table does not re-parse as the same rows (an unpaired "
                    + "backtick or a trailing backslash in a cell?); nothing written");
        }
    }
}
