package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The edit {@code coord-backlog-move} makes, with no I/O: chosen Open items and rows leave the plan for the backlog,
 * or come back. Each line moves as written (a gate marker is the only text ever added), after the last item or row of
 * the other file; both results are re-parsed and refused unless exactly those lines changed sides. Only what can wait
 * moves to the backlog: no row in flight or finished, no row another row left in the plan waits for, and no row
 * waiting on an {@code owner:} or {@code until:} part without a {@code [due:]} date, which nothing would ever surface.
 * A request it cannot carry out safely is a {@link CoordRowClose.Refusal}.
 */
public final class BacklogMove {

    private static final Set<String> IN_FLIGHT = Set.of("running", "done-unlanded", "broken");
    private static final Set<String> FINISHED = Set.of("landed", "dropped");
    private static final Pattern ROW_ID = Pattern.compile("T-[A-Z0-9][A-Z0-9-]*");

    /** What to move: keys (row ids, Open-item line numbers or unique text), the direction and the gate to set. */
    public record Request(List<String> keys, boolean back, @Nullable LocalDate due, List<String> after,
            LocalDate today) {

        public Request {
            keys = List.copyOf(keys);
            after = List.copyOf(after);
        }

        @Override
        public List<String> keys() {
            return List.copyOf(keys);
        }

        @Override
        public List<String> after() {
            return List.copyOf(after);
        }
    }

    /** How many Open item lines and table rows a file holds. */
    public record Counts(int openItems, int rows) {

        static Counts of(CoordPlan plan) {
            return new Counts(plan.openItems().size(), plan.table().map(table -> table.rows().size()).orElse(0));
        }
    }

    /** One file's counts before and after, and its new text. */
    public record Side(Counts before, Counts after, String content) {
    }

    /** One moved line: where it was, where it is now, and its text there. */
    public record Moved(int fromLine, int toLine, String text) {
    }

    /** Both files and what moved, Open items first. */
    public record Outcome(Side plan, Side backlog, List<Moved> moved) {

        public Outcome {
            moved = List.copyOf(moved);
        }

        @Override
        public List<Moved> moved() {
            return List.copyOf(moved);
        }
    }

    /** A new Open item in a file: the new text, the item's line and the counts before and after. */
    public record Added(String content, int line, Counts before, Counts after) {
    }

    /** {@code item} (a whole {@code - [ ] } line) after the last Open item of {@code content}. */
    public static Added add(String content, String item) {
        CoordPlan before = CoordPlan.parse(content);
        PlanInsert insert = EntryAdd.appendItem(before, item);
        return new Added(insert.content(), insert.line(), Counts.of(before),
                Counts.of(CoordPlan.parse(insert.content())));
    }

    /** The chosen lines of the source file, each in file order. */
    private record Selection(List<CoordPlan.OpenItem> items, List<CoordPlan.Row> rows) {
    }

    private BacklogMove() {
    }

    /** Moves between {@code plan} and {@code backlog}; {@code landed} are the ledger's landed ids. */
    public static Outcome move(CoordPlan plan, CoordPlan backlog, Request request, Set<String> landed) {
        refuseGate(request, Stream.of(Backlog.rowIds(plan), Backlog.rowIds(backlog), landed)
                .flatMap(Set::stream).collect(Collectors.toSet()));
        CoordPlan source = request.back() ? backlog : plan;
        CoordPlan target = request.back() ? plan : backlog;
        Selection selection = select(source, request.keys());
        refuseItems(source, selection.items());
        List<String> items = selection.items().stream()
                .map(item -> BacklogGate.set(item.text(), request.due(), request.after())).toList();
        List<String> rows = selection.rows().stream().map(row -> gatedRow(source, row, request)).toList();
        refuseRows(source, target, selection.rows(), rows, request.back());
        String remaining = without(source, selection);
        String received = append(source, target, items, rows);
        CoordPlan sourceAfter = CoordPlan.parse(remaining);
        CoordPlan targetAfter = CoordPlan.parse(received);
        verify(source, sourceAfter, target, targetAfter, selection, items, rows);
        Side from = new Side(Counts.of(source), Counts.of(sourceAfter), remaining);
        Side to = new Side(Counts.of(target), Counts.of(targetAfter), received);
        return new Outcome(request.back() ? to : from, request.back() ? from : to,
                moved(selection, targetAfter, items, rows));
    }

    private static void refuseGate(Request request, Set<String> known) {
        if (request.back() && (request.due() != null || !request.after().isEmpty())) {
            throw new CoordRowClose.Refusal("--due and --after gate a backlog item; they do not go with --back");
        }
        BacklogGate.refuseBad(request.due(), request.after(), request.today(), known);
    }

    private static Selection select(CoordPlan source, List<String> keys) {
        if (keys.isEmpty()) {
            throw new CoordRowClose.Refusal("name at least one row id or Open item");
        }
        List<CoordPlan.OpenItem> items = new ArrayList<>();
        List<CoordPlan.Row> rows = new ArrayList<>();
        Set<Integer> lines = new HashSet<>();
        for (String key : keys) {
            CoordPlan.Row row = row(source, key);
            int line;
            if (row == null) {
                CoordPlan.OpenItem item = item(source, key);
                items.add(item);
                line = item.line();
            } else {
                rows.add(row);
                line = row.line();
            }
            if (!lines.add(line)) {
                throw new CoordRowClose.Refusal("'" + key + "' selects line " + line + " a second time");
            }
        }
        items.sort(Comparator.comparingInt(CoordPlan.OpenItem::line));
        rows.sort(Comparator.comparingInt(CoordPlan.Row::line));
        return new Selection(items, rows);
    }

    /** The one row with the id {@code key}, or null when no row has it. */
    private static CoordPlan.@Nullable Row row(CoordPlan source, String key) {
        List<CoordPlan.Row> named = source.table().map(table -> table.rows().stream()
                .filter(row -> key.equals(Backlog.id(table, row))).toList()).orElse(List.of());
        if (named.size() > 1) {
            throw new CoordRowClose.Refusal(key + " names " + named.size() + " rows; fix the duplicate id first");
        }
        return named.isEmpty() ? null : named.getFirst();
    }

    /** The Open item {@code key} selects; a row id with no row never falls through to an item that mentions it. */
    private static CoordPlan.OpenItem item(CoordPlan source, String key) {
        if (ROW_ID.matcher(key).matches()) {
            throw new CoordRowClose.Refusal("no row " + key + " to move (to move an Open item that names it, give "
                    + "the item's line number or more of its text)");
        }
        return CoordItemClose.select(source, key);
    }

    private static void refuseItems(CoordPlan source, List<CoordPlan.OpenItem> items) {
        for (CoordPlan.OpenItem item : items) {
            if (item.ticked()) {
                throw new CoordRowClose.Refusal("line " + item.line() + " is ticked; close it with coord-close-item");
            }
            if (source.openItems().stream().anyMatch(next -> next.line() == item.line() + 1 && !next.checkbox())) {
                throw new CoordRowClose.Refusal("the item at line " + item.line() + " continues on the next line; "
                        + "join them first");
            }
        }
    }

    /** The row's line, with the request's gate appended to its title cell. */
    private static String gatedRow(CoordPlan source, CoordPlan.Row row, Request request) {
        String line = source.lines().get(row.line() - 1);
        if (request.due() == null && request.after().isEmpty()) {
            return line;
        }
        int column = gateColumn(source.table().orElseThrow(), row);
        String cell = row.cells().get(column);
        String gated = BacklogGate.set(cell, request.due(), request.after()).strip();
        int end = cellEnd(line, row.cells(), column);
        int from = line.lastIndexOf(cell, end);
        String edited = line.substring(0, from) + gated + line.substring(from + cell.length());
        List<String> expected = new ArrayList<>(row.cells());
        expected.set(column, gated);
        if (cell.isEmpty() || !CoordPlan.cells(edited).equals(expected)) {
            throw new CoordRowClose.Refusal("cannot add the gate to line " + row.line() + " without changing another "
                    + "cell; nothing written");
        }
        return edited;
    }

    /** The cell a row's gate goes in: its title, else its goal. */
    private static int gateColumn(CoordPlan.Table table, CoordPlan.Row row) {
        int column = table.column("title") >= 0 ? table.column("title") : table.column("goal");
        if (column < 0 || column >= row.cells().size()) {
            throw new CoordRowClose.Refusal("line " + row.line() + " has no title or goal cell to carry the gate");
        }
        return column;
    }

    /** The offset of the pipe that closes cell {@code column} of {@code line}. */
    private static int cellEnd(String line, List<String> cells, int column) {
        for (int at = line.indexOf('|'); at >= 0; at = line.indexOf('|', at + 1)) {
            if (CoordPlan.cells(line.substring(0, at + 1)).equals(cells.subList(0, column + 1))) {
                return at;
            }
        }
        throw new CoordRowClose.Refusal("the row's cell " + (column + 1) + " is not closed by a pipe; nothing written");
    }

    private static void refuseRows(CoordPlan source, CoordPlan target, List<CoordPlan.Row> rows, List<String> edited,
            boolean back) {
        if (rows.isEmpty()) {
            return;
        }
        if (back && target.table().isEmpty()) {
            throw new CoordRowClose.Refusal("the plan has no entries table to take a row");
        }
        CoordPlan.Table table = source.table().orElseThrow();
        Set<String> moving = rows.stream().map(row -> Backlog.id(table, row)).collect(Collectors.toSet());
        refuseTaken(target, moving, back);
        if (back) {
            rows.forEach(row -> refuseBlockerLeftBehind(table, row, moving));
        } else {
            for (int i = 0; i < rows.size(); i++) {
                refuseNotWaiting(table, rows.get(i), edited.get(i));
            }
            refuseDependantsLeftBehind(table, moving);
        }
    }

    private static void refuseTaken(CoordPlan target, Set<String> moving, boolean back) {
        Set<String> taken = Backlog.rowIds(target);
        List<String> both = moving.stream().filter(taken::contains).sorted().toList();
        if (!both.isEmpty()) {
            throw new CoordRowClose.Refusal(String.join(", ", both) + " already a row of the "
                    + (back ? "plan" : "backlog"));
        }
    }

    private static void refuseNotWaiting(CoordPlan.Table table, CoordPlan.Row row, String edited) {
        EntryRow entry = EntryRow.of(table, row);
        if (IN_FLIGHT.contains(entry.status())) {
            throw new CoordRowClose.Refusal(entry.id() + " is " + entry.status() + "; work in flight stays in the plan");
        }
        if (FINISHED.contains(entry.status())) {
            throw new CoordRowClose.Refusal(entry.id() + " is " + entry.status() + "; close it with coord-close-row");
        }
        EntryView.BlockedBy blockedBy = EntryView.blockedBy(entry.blockedBy(), table);
        if ((blockedBy.owner() != null || blockedBy.until() != null) && BacklogGate.parse(edited).due().isEmpty()) {
            throw new CoordRowClose.Refusal(entry.id() + " waits on '" + entry.blockedBy() + "', which no command can "
                    + "see happen; give --due with the day to look again, or leave it in the plan");
        }
    }

    private static void refuseDependantsLeftBehind(CoordPlan.Table table, Set<String> moving) {
        List<String> dependants = table.rows().stream().map(row -> EntryRow.of(table, row))
                .filter(entry -> entry.isLive() && !moving.contains(entry.id().replace("`", "")))
                .filter(entry -> EntryView.blockedBy(entry.blockedBy(), table).rows().stream()
                        .anyMatch(dependency -> moving.contains(dependency.id())))
                .map(EntryRow::id).toList();
        if (!dependants.isEmpty()) {
            throw new CoordRowClose.Refusal("rows staying in the plan wait for a moved row: "
                    + String.join(", ", dependants) + "; move them in the same command");
        }
    }

    private static void refuseBlockerLeftBehind(CoordPlan.Table table, CoordPlan.Row row, Set<String> moving) {
        EntryRow entry = EntryRow.of(table, row);
        List<String> left = EntryView.blockedBy(entry.blockedBy(), table).rows().stream()
                .filter(dependency -> dependency.known() && !moving.contains(dependency.id()))
                .map(EntryView.Dependency::id).toList();
        if (!left.isEmpty()) {
            throw new CoordRowClose.Refusal(entry.id() + " waits for " + String.join(", ", left)
                    + " in the backlog; bring them back in the same command");
        }
    }

    private static String without(CoordPlan source, Selection selection) {
        List<String> lines = new ArrayList<>(CoordPlan.split(source.render()));
        Stream.concat(selection.items().stream().map(CoordPlan.OpenItem::line),
                        selection.rows().stream().map(CoordPlan.Row::line))
                .sorted(Comparator.reverseOrder())
                .forEach(line -> lines.remove(line - 1));
        return String.join("", lines);
    }

    /** {@code target} with the item lines after its last Open item and the row lines after its last row. */
    private static String append(CoordPlan source, CoordPlan target, List<String> items, List<String> rows) {
        String content = target.render();
        for (String item : items) {
            content = EntryAdd.appendItem(CoordPlan.parse(content), item).content();
        }
        if (rows.isEmpty()) {
            return content;
        }
        CoordPlan.Table from = source.table().orElseThrow();
        if (CoordPlan.parse(content).table().isEmpty()) {
            content = withTable(source, from, content);
        }
        for (String row : rows) {
            CoordPlan current = CoordPlan.parse(content);
            CoordPlan.Table table = current.table().orElseThrow();
            if (!table.header().equals(from.header())) {
                throw new CoordRowClose.Refusal("the two tables have different headers; make them match first");
            }
            int after = table.rows().isEmpty() ? table.headerLine() + 1 : table.rows().getLast().line();
            content = PlanInsert.after(current, after, row).content();
        }
        return content;
    }

    /** {@code content} (a file with no table) followed by an empty table with the source table's header. */
    private static String withTable(CoordPlan source, CoordPlan.Table from, String content) {
        String lead = content.isEmpty() || content.endsWith("\n") ? "" : "\n";
        return content + lead + "\n## Entries\n\n" + source.lines().get(from.headerLine() - 1) + "\n"
                + source.lines().get(from.headerLine()) + "\n";
    }

    /** Refuses unless the chosen lines, and only they, left the source and arrived in the target. */
    private static void verify(CoordPlan source, CoordPlan sourceAfter, CoordPlan target, CoordPlan targetAfter,
            Selection selection, List<String> items, List<String> rows) {
        Set<Integer> gone = Stream.concat(selection.items().stream().map(CoordPlan.OpenItem::line),
                selection.rows().stream().map(CoordPlan.Row::line)).collect(Collectors.toSet());
        boolean kept = itemTexts(sourceAfter).equals(source.openItems().stream()
                .filter(item -> !gone.contains(item.line())).map(CoordPlan.OpenItem::text).toList())
                && rowCells(sourceAfter).equals(tableRows(source).stream()
                        .filter(row -> !gone.contains(row.line())).map(CoordPlan.Row::cells).toList());
        boolean arrived = itemTexts(targetAfter).equals(Stream.concat(itemTexts(target).stream(), items.stream())
                .toList())
                && rowCells(targetAfter).equals(Stream.concat(rowCells(target).stream(),
                        rows.stream().map(CoordPlan::cells)).toList());
        if (!kept || !arrived) {
            throw new CoordRowClose.Refusal("the result does not re-parse as exactly the chosen lines moved; nothing "
                    + "written");
        }
    }

    private static List<String> itemTexts(CoordPlan plan) {
        return plan.openItems().stream().map(CoordPlan.OpenItem::text).toList();
    }

    private static List<CoordPlan.Row> tableRows(CoordPlan plan) {
        return plan.table().map(CoordPlan.Table::rows).orElse(List.of());
    }

    private static List<List<String>> rowCells(CoordPlan plan) {
        return tableRows(plan).stream().map(CoordPlan.Row::cells).toList();
    }

    /** The moved lines with their new numbers: they are the last items and rows of the target. */
    private static List<Moved> moved(Selection selection, CoordPlan target, List<String> items, List<String> rows) {
        List<Moved> moved = new ArrayList<>();
        int firstItem = target.openItems().size() - items.size();
        for (int i = 0; i < items.size(); i++) {
            moved.add(new Moved(selection.items().get(i).line(), target.openItems().get(firstItem + i).line(),
                    items.get(i)));
        }
        int firstRow = tableRows(target).size() - rows.size();
        for (int i = 0; i < rows.size(); i++) {
            moved.add(new Moved(selection.rows().get(i).line(), tableRows(target).get(firstRow + i).line(), rows.get(i)));
        }
        return moved;
    }
}
