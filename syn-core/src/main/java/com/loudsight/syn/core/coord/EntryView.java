package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * One plan entry as {@code coord-get-entry} shows it: its plain cells, its tags resolved (the {@code class}
 * parsed with its latest start, each {@code serves} id looked up in the {@link ObjectiveRegistry}, each
 * {@code blocked-by} row id looked up in the plan) and the lint findings that concern it. A legacy row without the
 * tag columns reads as untagged. Pure: the caller supplies the plan and the lint environment.
 */
public record EntryView(Cells cells, ClassView entryClass, ServesView serves, String why, List<String> modules,
        BlockedBy blockedBy, List<CoordPlanLint.Finding> findings, @Nullable EntryFile entry) {

    private static final Pattern LIST_SEPARATOR = Pattern.compile("[,\\s]+");
    private static final Pattern COMMA = Pattern.compile(",");
    private static final Pattern SEMICOLON = Pattern.compile(";");
    private static final String OWNER = "owner:";
    private static final String UNTIL = "until:";

    public EntryView {
        modules = List.copyOf(modules);
        findings = List.copyOf(findings);
    }

    @Override
    public List<String> modules() {
        return List.copyOf(modules);
    }

    @Override
    public List<CoordPlanLint.Finding> findings() {
        return List.copyOf(findings);
    }

    /** The row's plain cells, as written ({@code -} kept). */
    public record Cells(int line, String id, String goal, String status, String tree, String sha, String verify,
            String nextAction) {
    }

    /**
     * The {@code class} cell: {@code parsed} is null when the cell is empty (untagged) or does not match the grammar;
     * for a fixed-date class exactly one of {@code latestStart} and {@code startUnknownReason} is set.
     */
    public record ClassView(String cell, @Nullable EntryClass parsed, @Nullable LocalDate latestStart,
            @Nullable String startUnknownReason) {

        public boolean untagged() {
            return cell.isEmpty();
        }
    }

    /** The {@code serves} cell: {@code none} written, the documents declaring no ids at all, and each id named. */
    public record ServesView(String cell, boolean none, boolean registryEmpty, List<Serve> ids) {

        public ServesView {
            ids = List.copyOf(ids);
        }

        @Override
        public List<Serve> ids() {
            return List.copyOf(ids);
        }

        public boolean untagged() {
            return cell.isEmpty();
        }
    }

    /** One served id; kind, status and title are null when no document declares it. */
    public record Serve(String id, @Nullable String kind, @Nullable String status, @Nullable String title,
            boolean outcome, boolean resolved) {
    }

    /** The {@code blocked-by} cell split on {@code ;}: row ids, an {@code owner:} action and an {@code until:} trigger. */
    public record BlockedBy(List<Dependency> rows, @Nullable String owner, @Nullable String until) {

        public BlockedBy {
            rows = List.copyOf(rows);
        }

        @Override
        public List<Dependency> rows() {
            return List.copyOf(rows);
        }

        public boolean isEmpty() {
            return rows.isEmpty() && owner == null && until == null;
        }
    }

    /** A row this one waits for: its current status word, or {@code known} false when no row has that id. */
    public record Dependency(String id, @Nullable String status, boolean known) {
    }

    /**
     * The entry file a pointer row names: {@code cell} as written, the file's resolved path, whether it exists and
     * its text (empty when it does not). Null in an {@link EntryView} for a legacy row, which has no {@code entry} cell.
     */
    public record EntryFile(String cell, String path, boolean exists, String body) {
    }

    /** As {@link #find(CoordPlan, String, CoordPlanLint.Environment, Path)} with no entry files to resolve. */
    public static Optional<EntryView> find(CoordPlan plan, String id, CoordPlanLint.Environment environment) {
        return find(plan, id, environment, null);
    }

    /**
     * The first row of {@code plan} with id {@code id}, or empty when the plan has no table or no such row. A pointer
     * row's {@code entry} cell is resolved against {@code plansDir} (the plan's directory) when that is not null.
     */
    public static Optional<EntryView> find(CoordPlan plan, String id, CoordPlanLint.Environment environment,
            @Nullable Path plansDir) {
        Optional<CoordPlan.Table> table = plan.table();
        if (table.isEmpty()) {
            return Optional.empty();
        }
        return table.get().rows().stream()
                .filter(row -> id.equals(row.cell(table.get(), "id").orElse("")))
                .findFirst()
                .map(row -> of(plan, table.get(), row, environment, plansDir));
    }

    private static EntryView of(CoordPlan plan, CoordPlan.Table table, CoordPlan.Row row,
            CoordPlanLint.Environment environment, @Nullable Path plansDir) {
        EntryRow tags = EntryRow.of(table, row);
        return new EntryView(cells(table, row), entryClass(tags.entryClass(), environment.settings()),
                serves(tags.serves(), environment.registry()), tags.why(), list(tags.modules()),
                blockedBy(tags.blockedBy(), table, environment.landedIds()), findings(plan, tags, environment),
                entryFile(table, row, plansDir));
    }

    private static @Nullable EntryFile entryFile(CoordPlan.Table table, CoordPlan.Row row, @Nullable Path plansDir) {
        if (table.column("entry") < 0 || plansDir == null) {
            return null;
        }
        String cell = cell(table, row, "entry").replace("`", "").strip();
        Path base = plansDir.toAbsolutePath().normalize();
        Path file = base.resolve(cell).normalize();
        if (cell.isEmpty() || "-".equals(cell) || !file.startsWith(base) || !Files.isRegularFile(file)) {
            return new EntryFile(cell, file.toString(), false, "");
        }
        try {
            return new EntryFile(cell, file.toString(), true, Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new EntryFile(cell, file.toString(), false, "");
        }
    }

    private static Cells cells(CoordPlan.Table table, CoordPlan.Row row) {
        String goal = cell(table, row, "goal");
        return new Cells(row.line(), cell(table, row, "id"), goal.isEmpty() ? cell(table, row, "title") : goal,
                cell(table, row, "status"),
                cell(table, row, "tree"), cell(table, row, "sha"), cell(table, row, "verify"),
                cell(table, row, "next action"));
    }

    private static String cell(CoordPlan.Table table, CoordPlan.Row row, String name) {
        return row.cell(table, name).orElse("").strip();
    }

    static ClassView entryClass(String cell, CoordSettings settings) {
        EntryClass parsed = EntryClass.parse(cell).orElse(null);
        if (parsed == null || parsed.kind() != EntryClass.Kind.FIXED_DATE) {
            return new ClassView(cell, parsed, null, null);
        }
        OptionalInt buffer = settings.fixedDateBufferDays();
        if (buffer.isEmpty()) {
            return new ClassView(cell, parsed, null, "start unknown: " + CoordSettings.FIXED_DATE_BUFFER_DAYS + " unset");
        }
        return new ClassView(cell, parsed, parsed.latestStart(buffer.getAsInt()).orElse(null), null);
    }

    static ServesView serves(String cell, ObjectiveRegistry registry) {
        String text = cell.replace("`", "").strip();
        if (text.isEmpty() || "none".equals(text)) {
            return new ServesView(text, !text.isEmpty(), registry.isEmpty(), List.of());
        }
        List<Serve> ids = Arrays.stream(COMMA.split(text, -1)).map(String::strip).filter(id -> !id.isEmpty())
                .map(id -> serve(id, registry)).toList();
        return new ServesView(text, false, registry.isEmpty(), ids);
    }

    private static Serve serve(String id, ObjectiveRegistry registry) {
        return registry.get(id)
                .map(objective -> new Serve(id, objective.kind(), objective.status(), objective.title(),
                        registry.isOutcome(id), true))
                .orElseGet(() -> new Serve(id, null, null, null, false, false));
    }

    private static List<String> list(String cell) {
        String text = cell.replace("`", "").strip();
        return text.isEmpty() ? List.of() : List.of(LIST_SEPARATOR.split(text));
    }

    static BlockedBy blockedBy(String cell, CoordPlan.Table table) {
        return blockedBy(cell, table, Set.of());
    }

    /** As above; an id absent from the table but in {@code ledgerLanded} is a known, landed dependency. */
    static BlockedBy blockedBy(String cell, CoordPlan.Table table, Set<String> ledgerLanded) {
        List<Dependency> rows = new ArrayList<>();
        String owner = null;
        String until = null;
        for (String part : SEMICOLON.split(cell.replace("`", ""), -1)) {
            String text = part.strip();
            if (labelled(text, OWNER)) {
                owner = text.substring(OWNER.length()).strip();
            } else if (labelled(text, UNTIL)) {
                until = text.substring(UNTIL.length()).strip();
            } else if (!text.isEmpty() && !"-".equals(text)) {
                rows.add(dependency(text, table, ledgerLanded));
            }
        }
        return new BlockedBy(rows, owner, until);
    }

    /** Whether {@code text} starts with {@code label}, ignoring case. */
    private static boolean labelled(String text, String label) {
        return text.regionMatches(true, 0, label, 0, label.length());
    }

    private static Dependency dependency(String id, CoordPlan.Table table, Set<String> ledgerLanded) {
        return table.rows().stream()
                .filter(row -> id.equals(row.cell(table, "id").orElse("")))
                .findFirst()
                .map(row -> new Dependency(id, CoordPlanLint.statusWord(row.cell(table, "status").orElse("")), true))
                .orElseGet(() -> ledgerLanded.contains(id) ? new Dependency(id, RowStatus.LANDED.word(), true)
                        : new Dependency(id, null, false));
    }

    /** The plan's findings on this row's line or naming its id as a word. */
    private static List<CoordPlanLint.Finding> findings(CoordPlan plan, EntryRow row,
            CoordPlanLint.Environment environment) {
        Pattern named = Pattern.compile("(?<![A-Za-z0-9-])" + Pattern.quote(row.id()) + "(?![A-Za-z0-9-])");
        return CoordPlanLint.lint(plan, environment).stream()
                .filter(finding -> finding.line() == row.line() || named.matcher(finding.detail()).find())
                .toList();
    }
}
