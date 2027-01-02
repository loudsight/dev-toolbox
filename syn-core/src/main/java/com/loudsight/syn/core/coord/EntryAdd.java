package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Builds and checks one new coordinator-plan entry ({@code coord-add-entry}): a {@code ready} row appended after the
 * table's last row, or, when the request names no class or no objective, a {@code PARKED} Open item in the
 * {@link Backlog} instead ({@code PROJECT_ROADMAP.md}, the iteration loop, rule 6). Malformed arguments throw
 * {@link Malformed}; anything the plan, the backlog or the registry rules out throws {@link CoordRowClose.Refusal}
 * naming the fix. The result is re-parsed and refused unless exactly the one line was added and every other byte
 * kept. Pure: the plan, backlog, registry, date and module check come in as values.
 */
public final class EntryAdd {

    /** The tag columns the entries table must have before an entry can be added. */
    public static final List<String> TAG_COLUMNS = List.of("serves", "class", "modules", "blocked-by");
    /** Characters of the goal a row's title cell keeps. */
    private static final int TITLE_CHARS = 60;
    private static final String KINDS = Arrays.stream(EntryClass.Kind.values()).map(EntryClass.Kind::token)
            .reduce((a, b) -> a + ", " + b).orElse("");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Pattern ESTIMATE = Pattern.compile("(\\d{1,4})d");

    /** Arguments that cannot form an entry at all (exit 2). */
    public static final class Malformed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public Malformed(String message) {
            super(message);
        }
    }

    /** What the caller asked for; null for an option not given. */
    public record Request(String id, String goal, String verify, String modules, @Nullable String entryClass,
            @Nullable LocalDate due, @Nullable String estimate, @Nullable String serves, @Nullable String why,
            @Nullable String blockedBy, @Nullable String nextAction) {
    }

    /** What the checks read outside the plan. */
    public record Checks(ObjectiveRegistry registry, LocalDate today, Predicate<String> moduleExists) {
    }

    /** Whether a row was added or the entry parked as an Open item. */
    public enum Kind {
        ADDED, PARKED
    }

    /**
     * The one inserted line ({@code row} or {@code openItem}, the other empty), the new content and its diff. For an
     * added row {@code entryFile} (the row's entry cell) and {@code entryContent} are the entry file to create
     * beside the plan; both null for a parked item.
     */
    public record Outcome(Kind kind, int line, String row, String openItem, String content, String diff,
            @Nullable String entryFile, @Nullable String entryContent, List<String> warnings) {

        public Outcome {
            warnings = List.copyOf(warnings);
        }

        @Override
        public List<String> warnings() {
            return List.copyOf(warnings);
        }
    }

    private EntryAdd() {
    }

    /** Checks the arguments alone; throws {@link Malformed} naming the allowed values. */
    public static void validate(Request request) {
        if (!ID.matcher(request.id()).matches()) {
            throw new Malformed("the id '" + request.id() + "' must be letters, digits, '.', '_' or '-'");
        }
        if (texts(request).stream().anyMatch(text -> text.contains("\n") || text.contains("\r"))) {
            throw new Malformed("one-line text only; a value holds a line break");
        }
        tags(request);
    }

    private static void tags(Request request) {
        if (request.entryClass() != null) {
            classCell(request);
        } else if (request.due() != null || request.estimate() != null) {
            throw new Malformed("--due and --estimate go with --class fixed-date only");
        }
        String serves = request.serves();
        if (serves != null && !validServes(serves)) {
            throw new Malformed("--serves '" + serves + "': write comma-separated obj-…/step-… ids or none");
        }
    }

    private static List<String> texts(Request request) {
        List<String> texts = new ArrayList<>(List.of(request.goal(), request.verify(), request.modules()));
        Arrays.asList(request.why(), request.blockedBy(), request.nextAction(), request.serves(),
                request.entryClass()).forEach(text -> {
                    if (text != null) {
                        texts.add(text);
                    }
                });
        return texts;
    }

    /** The class cell for the request's {@code --class}, {@code --due} and {@code --estimate}. */
    private static String classCell(Request request) {
        String token = String.valueOf(request.entryClass()).strip();
        boolean fixedDate = EntryClass.Kind.FIXED_DATE.token().equals(token);
        if (!fixedDate && (request.due() != null || request.estimate() != null)) {
            throw new Malformed("--due and --estimate go with --class fixed-date only");
        }
        String cell = fixedDate ? fixedDateCell(request) : token;
        if (EntryClass.parse(cell).isEmpty()) {
            throw new Malformed("--class '" + token + "' is not one of: " + KINDS);
        }
        return cell;
    }

    private static String fixedDateCell(Request request) {
        String estimate = request.estimate();
        if (request.due() == null || estimate == null) {
            throw new Malformed("--class fixed-date needs --due YYYY-MM-DD and --estimate Nd");
        }
        if (!ESTIMATE.matcher(estimate.strip()).matches()) {
            throw new Malformed("--estimate '" + estimate + "': write whole days, e.g. 3d");
        }
        return "fixed-date due " + request.due() + " est " + estimate.strip();
    }

    private static boolean validServes(String serves) {
        String text = serves.strip();
        return "none".equals(text)
                || Arrays.stream(text.split(",", -1)).map(String::strip).allMatch(ObjectiveRegistry::isId);
    }

    /**
     * The new entry in {@code plan}, or its parked Open item in {@code backlog} (the outcome's content is then the
     * backlog's); refused with the fix when a rule rules it out.
     */
    public static Outcome add(CoordPlan plan, CoordPlan backlog, Request request, Checks checks) {
        validate(request);
        CoordPlan.Table table = plan.table().orElseThrow(() -> new CoordRowClose.Refusal(
                "the plan has no entries table"));
        CoordPlanLint.requireEntryColumn(plan);
        refuseDuplicate(table, request.id());
        if (Backlog.rowIds(backlog).contains(request.id())) {
            throw new CoordRowClose.Refusal(request.id() + " is already an entry in the backlog; move it back "
                    + "out of the backlog or pick a new id");
        }
        if (request.serves() == null) {
            throw new CoordRowClose.Refusal(request.id() + " names no --serves: every entry serves an objective (or "
                    + "'none'). " + validIds(checks.registry()));
        }
        if (request.entryClass() == null) {
            return park(backlog, request, checks.today());
        }
        refuseOldHeader(table);
        List<String> warnings = new ArrayList<>();
        EntryChecks.check(plan, table, request, checks, warnings);
        return addRow(plan, table, request, warnings);
    }

    private static String validIds(ObjectiveRegistry registry) {
        return registry.isEmpty() ? "Write comma-separated obj-…/step-… ids or none."
                : "Valid ids: " + String.join(", ", registry.ids()) + ", or none.";
    }

    private static void refuseDuplicate(CoordPlan.Table table, String id) {
        boolean taken = table.rows().stream().anyMatch(row -> id.equals(EntryRow.of(table, row).id()));
        if (taken) {
            throw new CoordRowClose.Refusal(id + " is already an entry; pick a new id or edit that entry");
        }
    }

    private static void refuseOldHeader(CoordPlan.Table table) {
        List<String> missing = TAG_COLUMNS.stream().filter(column -> table.column(column) < 0).toList();
        if (!missing.isEmpty() || table.column("id") < 0) {
            throw new CoordRowClose.Refusal("the entries table header (line " + table.headerLine() + ") lacks "
                    + String.join(", ", missing) + "; the owner migrates the header to end in '| "
                    + String.join(" | ", TAG_COLUMNS) + " |' first");
        }
    }

    private static Outcome addRow(CoordPlan plan, CoordPlan.Table table, Request request, List<String> warnings) {
        List<String> cells = cells(table, request);
        String row = "| " + String.join(" | ", cells) + " |";
        refuseNotLive(table, request, row);
        int after = table.rows().isEmpty() ? table.headerLine() + 1 : table.rows().getLast().line();
        PlanInsert insert = PlanInsert.after(plan, after, row);
        verifyRow(plan, insert, cells);
        return new Outcome(Kind.ADDED, insert.line(), row, "", insert.content(), insert.diff(),
                EntryFiles.cell(request.id()),
                EntryFiles.render(request.id(), request.goal(), request.verify(), request.nextAction(), request.why()),
                warnings);
    }

    private static void refuseNotLive(CoordPlan.Table table, Request request, String row) {
        String blockedBy = request.blockedBy() == null ? "" : request.blockedBy();
        if (!LiveOnly.row(row, request.id(), blockedBy, table)) {
            throw new CoordRowClose.Refusal(request.id() + " is neither handed over nor a pending owner question, so "
                    + "it does not go in the plan: start --goal with [handed-over] if it was handed over, give "
                    + "--blocked-by 'owner: <action>' if it waits on the owner, or leave out --class to park it in "
                    + "the backlog");
        }
    }

    private static List<String> cells(CoordPlan.Table table, Request request) {
        Map<String, @Nullable String> values = new LinkedHashMap<>();
        values.put("id", request.id());
        values.put("title", titleText(request.goal()));
        values.put("entry", EntryFiles.cell(request.id()));
        values.put("status", RowStatus.READY.word());
        values.put("sha", "-");
        values.put("serves", request.serves());
        values.put("class", classCell(request));
        values.put("modules", request.modules());
        values.put("blocked-by", request.blockedBy());
        return table.header().stream().map(column -> escape(values.get(column))).toList();
    }

    /**
     * The first {@value #TITLE_CHARS} characters of {@code goal}, unescaped; backticks are dropped when the cut
     * would leave one unpaired.
     */
    private static String titleText(String goal) {
        String flat = goal.strip();
        int end = flat.offsetByCodePoints(0, Math.min(TITLE_CHARS, flat.codePointCount(0, flat.length())));
        String cut = flat.substring(0, end).strip();
        if (cut.chars().filter(c -> c == '`').count() % 2 != 0) {
            cut = cut.replace("`", "");
        }
        return cut;
    }

    /** Cell text as the parser reads it back: trimmed, a pipe escaped, an empty value written {@code -}. */
    static String escape(@Nullable String text) {
        String value = text == null ? "" : text.strip();
        return value.isEmpty() ? "-" : value.replace("|", "\\|");
    }

    private static void verifyRow(CoordPlan plan, PlanInsert insert, List<String> cells) {
        CoordPlan edited = CoordPlan.parse(insert.content());
        CoordPlan.Table before = plan.table().orElseThrow();
        CoordPlan.Table after = edited.table().orElseThrow(() -> new CoordRowClose.Refusal("the edit lost the table"));
        boolean one = after.rows().size() == before.rows().size() + 1
                && after.rows().getLast().line() == insert.line() && after.rows().getLast().cells().equals(cells)
                && after.rows().subList(0, before.rows().size()).equals(before.rows());
        if (!one || !insert.onlyInserted(plan.render())) {
            throw new CoordRowClose.Refusal("the new row does not re-parse as exactly one added entry (an unpaired "
                    + "backtick or a trailing backslash in a value?); nothing written");
        }
    }

    private static Outcome park(CoordPlan backlog, Request request, LocalDate today) {
        String item = "- [ ] PARKED " + request.id() + ": " + request.goal().strip() + ", names no class "
                + "(source: coord-add-entry; " + today + ")";
        PlanInsert insert = appendItem(backlog, item);
        return new Outcome(Kind.PARKED, insert.line(), "", item, insert.content(), insert.diff(), null, null,
                List.of());
    }

    /**
     * {@code item} (a whole {@code - [ ] } line) after the last Open item of {@code plan}, refused unless exactly that
     * item was added and every other byte kept.
     */
    static PlanInsert appendItem(CoordPlan plan, String item) {
        int heading = plan.openItemsLine();
        if (heading == 0) {
            throw new CoordRowClose.Refusal("there is no '## Open items' section to add the item to; nothing written");
        }
        List<CoordPlan.OpenItem> items = plan.openItems();
        PlanInsert insert = PlanInsert.after(plan, items.isEmpty() ? heading : items.getLast().line(), item);
        verifyItem(plan, insert, item);
        return insert;
    }

    private static void verifyItem(CoordPlan plan, PlanInsert insert, String item) {
        CoordPlan edited = CoordPlan.parse(insert.content());
        boolean one = edited.openItems().size() == plan.openItems().size() + 1
                && edited.openItems().stream().anyMatch(o -> o.line() == insert.line() && o.text().equals(item))
                && edited.table().map(CoordPlan.Table::rows).equals(plan.table().map(t -> shifted(t, insert.line())));
        if (!one || !insert.onlyInserted(plan.render())) {
            throw new CoordRowClose.Refusal("the new Open item does not re-parse as exactly one added item; "
                    + "nothing written");
        }
    }

    /** {@code table}'s rows as they read once a line is inserted at {@code inserted}. */
    private static List<CoordPlan.Row> shifted(CoordPlan.Table table, int inserted) {
        return table.rows().stream()
                .map(row -> row.line() >= inserted ? new CoordPlan.Row(row.line() + 1, row.cells()) : row).toList();
    }
}
