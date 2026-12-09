package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The coordinator plan ({@code coord.plan}, default {@code kb/plans/coordinator-plan.md}) as the coordinate skill writes it: a
 * {@code **Handover <date>**} paragraph, a {@code ## Open items} checklist and one pipe table of task rows. Every
 * line is kept verbatim with its terminator, so {@link #render()} gives the input back byte for byte; a later
 * editor ({@code coord-close-row}) changes lines through this model and refuses when that round trip fails.
 * Line numbers are 1-based; 0 means "not present".
 */
public final class CoordPlan {

    private static final Pattern HANDOVER = Pattern.compile("^\\*\\*Handover\\b.*");
    private static final Pattern OPEN_ITEMS_HEADING = Pattern.compile("^##\\s+Open items\\s*$");
    private static final Pattern SEPARATOR = Pattern.compile("^\\s*\\|(\\s*:?-+:?\\s*\\|)+\\s*$");

    /** One line of the {@code ## Open items} section that is not blank; {@code checkbox} is false for any other shape. */
    public record OpenItem(int line, String text, boolean checkbox, boolean ticked) {
    }

    /** The task table: its header cells and the rows that follow the separator line. */
    public record Table(int headerLine, List<String> header, List<Row> rows) {

        public Table {
            header = List.copyOf(header);
            rows = List.copyOf(rows);
        }

        @Override
        public List<String> header() {
            return List.copyOf(header);
        }

        @Override
        public List<Row> rows() {
            return List.copyOf(rows);
        }

        /** The 0-based index of the header cell named exactly {@code name} (the skill writes them lowercase), or -1. */
        public int column(String name) {
            return header.indexOf(name);
        }
    }

    /** One table row: its line and its trimmed cells, text kept as written (backticks included). */
    public record Row(int line, List<String> cells) {

        public Row {
            cells = List.copyOf(cells);
        }

        @Override
        public List<String> cells() {
            return List.copyOf(cells);
        }

        /** The cell under header {@code name}, empty when the table has no such column or the row is short. */
        public Optional<String> cell(Table table, String name) {
            int index = table.column(name);
            return index >= 0 && index < cells.size() ? Optional.of(cells.get(index)) : Optional.empty();
        }
    }

    private final List<String> raw;
    private final List<String> text;
    private final int handoverLine;
    private final List<OpenItem> openItems;
    private final Optional<Table> table;

    private CoordPlan(List<String> raw) {
        this.raw = List.copyOf(raw);
        this.text = raw.stream().map(CoordPlan::content).toList();
        this.handoverLine = findHandover(text);
        this.openItems = findOpenItems(text);
        this.table = findTable(text);
    }

    /** Parses {@code content}; never fails, unknown text is simply kept. */
    public static CoordPlan parse(String content) {
        return new CoordPlan(split(content));
    }

    /** {@code content} as lines that keep their terminators, so joining them gives it back. */
    static List<String> split(String content) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start < content.length()) {
            int end = content.indexOf('\n', start);
            int next = end < 0 ? content.length() : end + 1;
            lines.add(content.substring(start, next));
            start = next;
        }
        return lines;
    }

    /** The file content exactly as parsed. */
    public String render() {
        return String.join("", raw);
    }

    /** Every line without its terminator; index {@code n - 1} is line {@code n}. */
    public List<String> lines() {
        return List.copyOf(text);
    }

    /** The line of the first {@code **Handover} paragraph, or 0. */
    public int handoverLine() {
        return handoverLine;
    }

    /** The line of the {@code ## Open items} heading, or 0. */
    public int openItemsLine() {
        for (int i = 0; i < text.size(); i++) {
            if (OPEN_ITEMS_HEADING.matcher(text.get(i)).matches()) {
                return i + 1;
            }
        }
        return 0;
    }

    public List<OpenItem> openItems() {
        return List.copyOf(openItems);
    }

    public Optional<Table> table() {
        return table;
    }

    private static String content(String line) {
        String stripped = line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
        return stripped.endsWith("\r") ? stripped.substring(0, stripped.length() - 1) : stripped;
    }

    private static int findHandover(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (HANDOVER.matcher(lines.get(i)).matches()) {
                return i + 1;
            }
        }
        return 0;
    }

    private static List<OpenItem> findOpenItems(List<String> lines) {
        int heading = 0;
        while (heading < lines.size() && !OPEN_ITEMS_HEADING.matcher(lines.get(heading)).matches()) {
            heading++;
        }
        List<OpenItem> items = new ArrayList<>();
        for (int i = heading + 1; i < lines.size() && !endsOpenItems(lines.get(i)); i++) {
            String line = lines.get(i);
            if (!line.isBlank()) {
                boolean ticked = line.startsWith("- [x] ") || line.startsWith("- [X] ");
                items.add(new OpenItem(i + 1, line, ticked || line.startsWith("- [ ] "), ticked));
            }
        }
        return List.copyOf(items);
    }

    private static boolean endsOpenItems(String line) {
        String trimmed = line.stripLeading();
        return trimmed.startsWith("#") || trimmed.startsWith("|");
    }

    private static Optional<Table> findTable(List<String> lines) {
        for (int i = 0; i + 1 < lines.size(); i++) {
            if (isTableLine(lines.get(i)) && SEPARATOR.matcher(lines.get(i + 1)).matches()) {
                List<Row> rows = new ArrayList<>();
                for (int j = i + 2; j < lines.size() && isTableLine(lines.get(j)); j++) {
                    rows.add(new Row(j + 1, cells(lines.get(j))));
                }
                return Optional.of(new Table(i + 1, cells(lines.get(i)), List.copyOf(rows)));
            }
        }
        return Optional.empty();
    }

    private static boolean isTableLine(String line) {
        return line.stripLeading().startsWith("|");
    }

    /**
     * Splits a pipe-table line into trimmed cells. A pipe inside backticks or escaped with a backslash is cell
     * text, not a separator.
     */
    static List<String> cells(String line) {
        String body = line.strip();
        body = body.startsWith("|") ? body.substring(1) : body;
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean code = false;
        int i = 0;
        while (i < body.length()) {
            char c = body.charAt(i);
            int step = 1;
            if (c == '\\' && i + 1 < body.length()) {
                cell.append(c).append(body.charAt(i + 1));
                step = 2;
            } else if (c == '|' && !code) {
                cells.add(cell.toString().strip());
                cell.setLength(0);
            } else {
                code ^= c == '`';
                cell.append(c);
            }
            i += step;
        }
        if (!cell.toString().isBlank()) {
            cells.add(cell.toString().strip());
        }
        return List.copyOf(cells);
    }
}
