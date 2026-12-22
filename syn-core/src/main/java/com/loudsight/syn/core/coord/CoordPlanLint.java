package com.loudsight.syn.core.coord;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The structural rules the coordinate skill ({@code .claude/skills/coordinate/SKILL.md} § Task table and Round step
 * 8) sets for its plan, checked without judgment: row statuses from the allowed set, no {@code landed} or
 * {@code dropped} row left in the table, a {@code landed} row's sha
 * present in the repo, a {@code running} row's tree on disk, unique row ids, no Handover paragraph (it lives in its own optional handover file), Open items
 * shaped {@code - [ ] <item> (source; date)} and not left ticked, row cell counts matching the header, no raw
 * merge-conflict markers, and a ready row's {@code <field>: none} without its one-line reason (the field named by {@code coord.reason-field}, off by default). With an objective
 * registry it also checks the prioritisation tags ({@link CoordTagLint}). It never edits the plan.
 */
public final class CoordPlanLint {

    /** The task-table statuses the skill allows; the first word of the status cell must be one of these. */
    public static final Set<String> STATUSES = Set.of(
            "ready", "running", "done-unlanded", "landed", "broken", "blocked", "needs-split", "dropped");

    /** The statuses of a closed row; such a row no longer belongs in the table ({@code finished-row}). */
    private static final Set<String> FINISHED = Set.of("landed", "dropped");
    private static final List<String> REQUIRED_COLUMNS = List.of("id", "tree", "status", "sha");
    /**
     * A pointer table (header has an {@code entry} column, rows point at {@code entries/<ID>.md}) has no tree column;
     * the running tree is the dispatcher's business there, so the running-tree check does not apply.
     */
    private static final List<String> POINTER_REQUIRED_COLUMNS = List.of("id", "status", "sha", "entry");
    private static final Pattern DATED_PARENTHESIS = Pattern.compile("\\([^()]*\\d{4}-\\d{2}-\\d{2}[^()]*\\)");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{7,40}");
    /** A sha landed in another repo ({@code coord-close-row --external-repo}): {@code owner/name@sha}, not looked up here. */
    private static final Pattern EXTERNAL_SHA = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@[0-9a-f]{7,40}");
    private static final Pattern CONFLICT_MARKER = Pattern.compile("^(?:<{7}|>{7}|\\|{7})(?: .*)?$|^={7}$");
    private static final Pattern STATUS_WORD = Pattern.compile("[\\s,;:.()]+");
    /** Finding codes that are warnings: reported, but they do not fail the check. */
    public static final Set<String> WARNINGS = Set.of("serves-inactive", "objectives-missing", "roadmap-missing",
            "registry-empty", "item-too-long", "archived-with-open-claim");
    /** An Open item over this many bytes is {@code item-too-long}: it belongs in a kb plan or issue, not the plan. */
    static final int ITEM_MAX_BYTES = 300;
    private static final Pattern ROW_ID = Pattern.compile("(?<![\\w-])T-[A-Z0-9][A-Z0-9-]*");
    static final Pattern OPEN_CLAIM = Pattern.compile("OWNER:|owner:|[Uu]nproven");

    /** What the lint reads outside the plan; a seam so tests and {@code coord-close-row} can supply their own. */
    public interface Environment {

        /** False when there is no git repo to look shas up in; the sha check is then skipped. */
        boolean hasRepo();

        boolean commitExists(String sha);

        /** False when there is no {@code origin/<branch>} ref ({@link CoordSettings#branch()}); the pushed check is then skipped. */
        default boolean hasOrigin() {
            return false;
        }

        /** Whether {@code sha} is on {@code origin/<branch>} as last fetched (local refs only, no network). */
        default boolean onOrigin(String sha) {
            return true;
        }

        /** Whether the tree path written in a row (absolute, or relative to the repo root) is a directory. */
        boolean treeExists(String tree);

        /** The day date rules are judged on; the clock seam ({@code --today}). */
        default LocalDate today() {
            return LocalDate.now(Clock.systemUTC());
        }

        /** Ids of rows the landed ledger counts as landed (archived from the plan); a dependency on one is not dangling. */
        default Set<String> landedIds() {
            return Set.of();
        }

        /** The declared objective ids; {@link ObjectiveRegistry#NONE} skips the tag checks. */
        default ObjectiveRegistry registry() {
            return ObjectiveRegistry.NONE;
        }

        default CoordSettings settings() {
            return CoordSettings.defaults();
        }
    }

    /** One defect: its 1-based line (0 = the whole file), a stable code and the row id or text it concerns. */
    public record Finding(int line, String code, String detail) {

        @Override
        public String toString() {
            return "line " + line + ": " + code + ": " + detail;
        }

        /** Whether this finding is a warning ({@link #WARNINGS}) rather than a defect. */
        public boolean warning() {
            return WARNINGS.contains(code);
        }
    }

    private CoordPlanLint() {
    }

    /** Every finding in {@code plan}, ordered by line. */
    public static List<Finding> lint(CoordPlan plan, Environment environment) {
        return lint(plan, environment, null);
    }

    /**
     * As {@link #lint(CoordPlan, Environment)}; with {@code plansDir} (the plan's directory) a pointer table's entry
     * files are checked too ({@code entry-missing}, {@code entry-orphan}, {@code entry-section-missing}).
     */
    public static List<Finding> lint(CoordPlan plan, Environment environment, @Nullable Path plansDir) {
        List<Finding> findings = new ArrayList<>();
        if (plansDir != null) {
            plan.table().ifPresent(table -> EntryFiles.lint(table, plansDir, environment.settings(), findings));
        }
        conflictMarkers(plan, findings);
        handover(plan, findings);
        openItems(plan, findings);
        Set<String> deferred = plansDir == null ? Set.of() : Backlog.rowIds(Backlog.in(plansDir));
        plan.table().ifPresent(table -> openClaims(plan, table, environment, deferred, findings));
        plan.table().ifPresent(table -> table(table, environment, findings));
        plan.table().ifPresent(table -> CoordTagLint.check(plan, table, environment, findings));
        findings.sort(Comparator.comparingInt(Finding::line));
        return List.copyOf(findings);
    }

    private static void conflictMarkers(CoordPlan plan, List<Finding> findings) {
        List<String> lines = plan.lines();
        for (int i = 0; i < lines.size(); i++) {
            if (CONFLICT_MARKER.matcher(lines.get(i)).matches()) {
                findings.add(new Finding(i + 1, "conflict-marker", lines.get(i)));
            }
        }
    }

    /** The handover lives in its own optional file, not the plan (a plan-resident one is re-read every start). */
    private static void handover(CoordPlan plan, List<Finding> findings) {
        int line = plan.handoverLine();
        if (line != 0) {
            findings.add(new Finding(line, "handover-in-plan",
                    "move the **Handover paragraph out of the plan into its own handover file"));
        }
    }

    private static void openItems(CoordPlan plan, List<Finding> findings) {
        for (CoordPlan.OpenItem item : plan.openItems()) {
            if (!item.checkbox()) {
                findings.add(new Finding(item.line(), "open-item-malformed", "not a '- [ ] ' checklist line"));
            } else if (item.ticked()) {
                findings.add(new Finding(item.line(), "open-item-ticked", "ticked items are deleted once verified done"));
            } else if (!DATED_PARENTHESIS.matcher(item.text()).find()) {
                findings.add(new Finding(item.line(), "open-item-undated", "no (source; YYYY-MM-DD)"));
            }
            int bytes = item.text().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > ITEM_MAX_BYTES) {
                findings.add(new Finding(item.line(), "item-too-long", bytes + " bytes exceeds " + ITEM_MAX_BYTES
                        + ": keep the Open item to a line and link the detail"));
            }
        }
    }

    /**
     * An Open item that carries an owner decision or unproven claim for a row id neither the plan nor its backlog
     * ({@code deferred}) still has.
     */
    private static void openClaims(CoordPlan plan, CoordPlan.Table table, Environment environment,
            Set<String> deferred, List<Finding> findings) {
        Set<String> present = new HashSet<>(deferred);
        table.rows().forEach(row -> present.add(unquote(row.cell(table, "id").orElse(""))));
        for (CoordPlan.OpenItem item : plan.openItems()) {
            if (!OPEN_CLAIM.matcher(item.text()).find()) {
                continue;
            }
            Matcher ids = ROW_ID.matcher(item.text());
            while (ids.find()) {
                String id = ids.group();
                if (!present.contains(id)) {
                    findings.add(new Finding(item.line(), "archived-with-open-claim", id
                            + " is not in the task table" + (environment.landedIds().contains(id) ? " (landed ledger)" : "")
                            + " but this item carries an owner decision or unproven claim"));
                    break;
                }
            }
        }
    }

    /** A {@code blocked-by} row id that is in neither the plan nor the landed ledger. */
    private static void danglingDependencies(CoordPlan.Table table, CoordPlan.Row row, String id,
            Environment environment, List<Finding> findings) {
        if (table.column("blocked-by") < 0) {
            return;
        }
        EntryView.blockedBy(row.cell(table, "blocked-by").orElse(""), table, environment.landedIds()).rows().stream()
                .filter(dependency -> !dependency.known())
                .forEach(dependency -> findings.add(new Finding(row.line(), "dangling-dependency",
                        id + " depends on " + dependency.id() + ", which is in neither the plan nor the landed ledger")));
    }

    private static void table(CoordPlan.Table table, Environment environment, List<Finding> findings) {
        requiredColumns(table, findings);
        Map<String, Integer> firstLine = new HashMap<>();
        for (CoordPlan.Row row : table.rows()) {
            String id = row.cell(table, "id").orElse("?");
            rowShape(table, row, id, firstLine, findings);
            danglingDependencies(table, row, id, environment, findings);
            String status = row.cell(table, "status").map(CoordPlanLint::statusWord).orElse("");
            if (table.column("status") >= 0 && !STATUSES.contains(status)) {
                findings.add(new Finding(row.line(), "bad-status", id + " '" + status + "'"));
            }
            if (FINISHED.contains(status)) {
                finishedRow(row, id, status, findings);
            }
            if ("landed".equals(status)) {
                landedSha(table, row, id, environment, findings);
            }
            if ("running".equals(status)) {
                runningTree(table, row, id, environment, findings);
            }
            if ("ready".equals(status)) {
                reasonFieldCheck(table, row, id, environment.settings(), findings);
            }
        }
    }

    /** A legacy row records the field in its next-action cell; a pointer row's entry text is checked in EntryFiles. */
    private static void reasonFieldCheck(CoordPlan.Table table, CoordPlan.Row row, String id, CoordSettings settings,
            List<Finding> findings) {
        if (table.column("entry") < 0) {
            ReasonField.lint(settings, row.line(), id, row.cell(table, "next action").orElse(""), findings);
        }
    }

    private static void requiredColumns(CoordPlan.Table table, List<Finding> findings) {
        boolean pointer = table.column("entry") >= 0;
        for (String column : pointer ? POINTER_REQUIRED_COLUMNS : REQUIRED_COLUMNS) {
            if (table.column(column) < 0) {
                findings.add(new Finding(table.headerLine(), "table-column-missing", column));
            }
        }
    }

    private static void rowShape(CoordPlan.Table table, CoordPlan.Row row, String id, Map<String, Integer> firstLine,
            List<Finding> findings) {
        int nextAction = table.column("next action");
        int minimum = nextAction < 0 ? table.header().size() : nextAction + 1;
        if (row.cells().size() > table.header().size() || row.cells().size() < minimum) {
            findings.add(new Finding(row.line(), "row-columns",
                    id + " has " + row.cells().size() + " cells, header has " + table.header().size()));
        }
        Integer earlier = firstLine.putIfAbsent(id, row.line());
        if (earlier != null) {
            findings.add(new Finding(row.line(), "duplicate-id", id + " (first at line " + earlier + ")"));
        }
    }

    /** The status cell's first word: {@code landed 2026-11-15 (verified)} is {@code landed}. */
    static String statusWord(String cell) {
        String[] words = STATUS_WORD.split(cell.strip(), 2);
        return words.length == 0 ? "" : words[0];
    }

    /** A closed row leaves the table in the session that closes it ({@code coord-close-row} deletes it). */
    private static void finishedRow(CoordPlan.Row row, String id, String status, List<Finding> findings) {
        String option = "dropped".equals(status) ? " --status dropped" : "";
        findings.add(new Finding(row.line(), "finished-row", id + " is " + status + " and still in the table: close it with "
                + "coord-close-row " + id + option + " --apply --commit-kb"));
    }

    private static void landedSha(CoordPlan.Table table, CoordPlan.Row row, String id, Environment environment,
            List<Finding> findings) {
        String sha = unquote(row.cell(table, "sha").orElse(""));
        if (EXTERNAL_SHA.matcher(sha).matches()) {
            return;
        }
        if (!SHA.matcher(sha).matches()) {
            findings.add(new Finding(row.line(), "landed-sha-missing", id + " '" + sha + "'"));
        } else if (environment.hasRepo() && !environment.commitExists(sha)) {
            findings.add(new Finding(row.line(), "landed-sha-unknown", id + " " + sha));
        } else if (environment.hasRepo() && environment.hasOrigin() && !environment.onOrigin(sha)) {
            findings.add(new Finding(row.line(), "landed-sha-unpushed", id + " " + sha));
        }
    }

    private static void runningTree(CoordPlan.Table table, CoordPlan.Row row, String id, Environment environment,
            List<Finding> findings) {
        if (table.column("entry") >= 0) {
            return;
        }
        String tree = unquote(row.cell(table, "tree").orElse(""));
        if (tree.isEmpty() || "-".equals(tree) || !environment.treeExists(tree)) {
            findings.add(new Finding(row.line(), "running-tree-missing", id + " " + (tree.isEmpty() ? "-" : tree)));
        }
    }

    private static String unquote(String cell) {
        return cell.replace("`", "").strip();
    }
}
