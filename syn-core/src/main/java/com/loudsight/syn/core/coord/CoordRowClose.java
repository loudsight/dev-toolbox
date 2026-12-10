package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The plan edit {@code coord-close-row} makes, with no I/O: the row deleted, or, while another row or an Open item
 * still names it (and the request does not force it), kept with its status (and sha) set and those holders listed;
 * Open items naming the row or its shas removed only when evidence is given for them (the coordinate skill: remove an
 * item only when verified done, naming the evidence); every other line kept byte for byte. A request it cannot carry
 * out safely is a {@link Refusal}.
 */
public final class CoordRowClose {

    private static final Pattern HEX = Pattern.compile("\\b[0-9a-f]{7,40}\\b");
    private static final Pattern LINE_KEY = Pattern.compile("\\d+");
    private static final Pattern NOT_PUSHED = Pattern.compile("not pushed|unpushed|\\blocal\\b|push\\b");
    private static final Pattern NOT_LANDED = Pattern.compile("not landed|unlanded|do not land");

    /** A request the command must refuse; the message names the reason. */
    public static final class Refusal extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public Refusal(String message) {
            super(message);
        }
    }

    /** What {@link #close} would do to a row; {@code force} deletes it even when something still names it. */
    public record Request(String rowId, String status, @Nullable String sha, List<String> shas, Map<String, String> evidence,
            LocalDate today, boolean force) {

        public Request {
            shas = List.copyOf(shas);
            evidence = new LinkedHashMap<>(evidence);
        }

        @Override
        public List<String> shas() {
            return List.copyOf(shas);
        }

        @Override
        public Map<String, String> evidence() {
            return new LinkedHashMap<>(evidence);
        }
    }

    /** An Open item removed on evidence. */
    public record Ticked(int line, String item, String evidence) {

        @Override
        public String toString() {
            return "line " + line + " (" + evidence + "): " + item;
        }
    }

    /**
     * The edited plan and what changed; {@code newStatus} is {@code deleted} when the row went. {@code dependants}
     * says what still names the row and how: why it was kept, or, deleted, what {@code force} deleted it from under.
     */
    public record Outcome(String oldStatus, String newStatus, String content, String diff, int added, int removed,
            List<Ticked> ticked, List<String> needsEvidence, List<String> dependants) {

        public Outcome {
            ticked = List.copyOf(ticked);
            needsEvidence = List.copyOf(needsEvidence);
            dependants = List.copyOf(dependants);
        }

        @Override
        public List<Ticked> ticked() {
            return List.copyOf(ticked);
        }

        @Override
        public List<String> needsEvidence() {
            return List.copyOf(needsEvidence);
        }

        @Override
        public List<String> dependants() {
            return List.copyOf(dependants);
        }
    }

    private CoordRowClose() {
    }

    /** The task table and the row with id {@code rowId}, or a refusal. */
    public static CoordPlan.Row row(CoordPlan plan, String rowId) {
        return find(plan, rowId).orElseThrow(() -> new Refusal(plan.table().isPresent()
                ? "no row " + rowId + " in the plan's task table" : "the plan has no task table"));
    }

    /** The row with id {@code rowId}, if the plan has a task table holding it. */
    public static Optional<CoordPlan.Row> find(CoordPlan plan, String rowId) {
        return plan.table().flatMap(table -> table.rows().stream()
                .filter(row -> rowId.equals(unquote(row.cell(table, "id").orElse("")))).findFirst());
    }

    /** A cell's text without backticks. */
    public static String unquote(String cell) {
        return cell.replace("`", "").strip();
    }

    /** Applies {@code request} to {@code plan}. */
    public static Outcome close(CoordPlan plan, Request request) {
        CoordPlan.Table table = plan.table().orElseThrow(() -> new Refusal("the plan has no task table"));
        CoordPlan.Row row = row(plan, request.rowId());
        String oldStatus = CoordPlanLint.statusWord(row.cell(table, "status").orElse(""));
        List<CoordPlan.OpenItem> candidates = plan.openItems().stream()
                .filter(item -> mentions(item.text(), request.rowId(), request.shas())).toList();
        Map<Integer, String> evidenceByLine = evidenceByLine(candidates, request);
        List<Ticked> ticked = new ArrayList<>();
        List<String> needsEvidence = new ArrayList<>();
        for (CoordPlan.OpenItem item : candidates) {
            String evidence = evidenceByLine.get(item.line());
            if (evidence == null) {
                needsEvidence.add("line " + item.line());
            } else {
                ticked.add(new Ticked(item.line(), item.text(), evidence));
            }
        }
        List<String> dependants = dependants(plan, table, row, request.rowId(), evidenceByLine);
        boolean deleteRow = request.force() || dependants.isEmpty();
        Map<Integer, @Nullable String> edits = new LinkedHashMap<>();
        edits.put(row.line(), deleteRow ? null : rowLine(table, row, request));
        ticked.forEach(item -> edits.put(item.line(), null));
        Edited edited = apply(plan, edits);
        String newStatus = deleteRow ? "deleted" : request.status();
        verify(edited.content(), request, deleteRow, ticked);
        return new Outcome(oldStatus, newStatus, edited.content(), edited.diff(), edited.added(), edited.removed(), ticked,
                needsEvidence, dependants);
    }

    /**
     * Open items whose wording the close makes stale: "not pushed" (or "push") for a sha now on origin, "not landed" for
     * a row now landed. {@code branch} is the one work lands on ({@link CoordSettings#branch()}). Printed for the
     * coordinator; never edited.
     */
    public static List<String> lint(CoordPlan plan, String rowId, List<String> shas, boolean pushed, boolean landed,
            String branch) {
        List<String> found = new ArrayList<>();
        for (CoordPlan.OpenItem item : plan.openItems()) {
            String lower = item.text().toLowerCase(Locale.ROOT);
            if (pushed && mentionsSha(item.text(), shas) && NOT_PUSHED.matcher(lower).find()) {
                found.add("line " + item.line() + " says not pushed; the sha is on origin/" + branch);
            }
            if (landed && mentionsId(item.text(), rowId) && NOT_LANDED.matcher(lower).find()) {
                found.add("line " + item.line() + " says not landed; " + rowId + " is landed");
            }
        }
        return found;
    }

    private static Map<Integer, String> evidenceByLine(List<CoordPlan.OpenItem> candidates, Request request) {
        Map<Integer, String> byLine = new LinkedHashMap<>();
        request.evidence().forEach((key, text) -> {
            List<CoordPlan.OpenItem> matched = candidates.stream()
                    .filter(item -> LINE_KEY.matcher(key).matches() ? item.line() == Integer.parseInt(key) : item.text().contains(key))
                    .toList();
            if (matched.size() != 1) {
                throw new Refusal("--evidence " + key + " matches " + matched.size() + " of the Open items naming "
                        + request.rowId() + " or its sha (give the item's line number or a unique part of its text)");
            }
            byLine.put(matched.getFirst().line(), text);
        });
        return byLine;
    }

    /**
     * What still names {@code rowId}, and how: another row (in its {@code blocked-by} cell or elsewhere), or an Open
     * item no evidence removes, saying when it carries {@code OWNER:}/{@code owner:}/{@code unproven} text. Deleting
     * the row would lose the dependency or the open claim.
     */
    private static List<String> dependants(CoordPlan plan, CoordPlan.Table table, CoordPlan.Row row, String rowId,
            Map<Integer, String> removed) {
        List<String> found = new ArrayList<>();
        for (CoordPlan.Row other : table.rows()) {
            if (other.line() != row.line()) {
                naming(table, other, rowId).ifPresent(how -> found.add("row "
                        + unquote(other.cell(table, "id").orElse("?")) + " (line " + other.line() + ") " + how));
            }
        }
        for (CoordPlan.OpenItem item : plan.openItems()) {
            if (!removed.containsKey(item.line()) && mentionsId(item.text(), rowId)) {
                boolean claim = CoordPlanLint.OPEN_CLAIM.matcher(item.text()).find();
                found.add("open item line " + item.line()
                        + (claim ? " carries an owner decision or unproven claim" : " names it"));
            }
        }
        return found;
    }

    /** How {@code other} names {@code rowId}, if it does. */
    private static Optional<String> naming(CoordPlan.Table table, CoordPlan.Row other, String rowId) {
        boolean blocked = EntryView.blockedBy(other.cell(table, "blocked-by").orElse(""), table).rows().stream()
                .anyMatch(dependency -> dependency.id().equals(rowId));
        if (blocked) {
            return Optional.of("lists it in blocked-by");
        }
        return other.cells().stream().anyMatch(cell -> mentionsId(cell, rowId)) ? Optional.of("names it")
                : Optional.empty();
    }

    private static String rowLine(CoordPlan.Table table, CoordPlan.Row row, Request request) {
        List<String> cells = new ArrayList<>(row.cells());
        int status = table.column("status");
        if (status >= 0 && status < cells.size()) {
            cells.set(status, request.status() + " " + request.today());
        }
        int sha = table.column("sha");
        if (request.sha() != null && sha >= 0 && sha < cells.size()) {
            cells.set(sha, "`" + request.sha() + "`");
        }
        return "| " + String.join(" | ", cells) + " |";
    }

    private record Edited(String content, String diff, int added, int removed) {
    }

    /** Replaces (or, for a null value, deletes) the given 1-based lines, keeping each line's terminator. */
    private static Edited apply(CoordPlan plan, Map<Integer, @Nullable String> edits) {
        List<String> raw = CoordPlan.split(plan.render());
        List<String> text = plan.lines();
        StringBuilder content = new StringBuilder();
        StringBuilder diff = new StringBuilder("--- plan\n+++ plan\n");
        int added = 0;
        int removed = 0;
        int newLine = 0;
        for (int i = 0; i < raw.size(); i++) {
            int line = i + 1;
            String old = text.get(i);
            if (!edits.containsKey(line)) {
                content.append(raw.get(i));
                newLine++;
                continue;
            }
            String replacement = edits.get(line);
            if (replacement == null) {
                diff.append("@@ -").append(line).append(",1 +").append(newLine).append(",0 @@\n-").append(old).append('\n');
                removed++;
            } else if (!replacement.equals(old)) {
                newLine++;
                content.append(replacement).append(raw.get(i).substring(old.length()));
                diff.append("@@ -").append(line).append(" +").append(newLine).append(" @@\n-").append(old).append("\n+")
                        .append(replacement).append('\n');
                added++;
                removed++;
            } else {
                newLine++;
                content.append(raw.get(i));
            }
        }
        return new Edited(content.toString(), added + removed == 0 ? "" : diff.toString(), added, removed);
    }

    /** Re-parses the edited plan and refuses unless it shows exactly the intended change. */
    private static void verify(String content, Request request, boolean deleteRow, List<Ticked> ticked) {
        CoordPlan edited = CoordPlan.parse(content);
        if (!edited.render().equals(content)) {
            throw new Refusal("the edited plan does not round trip");
        }
        verifyRow(edited, request, deleteRow);
        for (Ticked item : ticked) {
            if (edited.openItems().stream().anyMatch(open -> open.text().equals(item.item()))) {
                throw new Refusal("the edited plan still has the Open item at line " + item.line() + "; nothing written");
            }
        }
    }

    private static void verifyRow(CoordPlan edited, Request request, boolean deleteRow) {
        Optional<CoordPlan.Row> row = find(edited, request.rowId());
        boolean statusSet = row.flatMap(found -> edited.table().flatMap(table -> found.cell(table, "status")))
                .map(cell -> CoordPlanLint.statusWord(cell).equals(request.status())).orElse(false);
        boolean intended = deleteRow ? row.isEmpty() : statusSet;
        if (!intended) {
            throw new Refusal("the edited plan does not show row " + request.rowId() + " as intended; nothing written");
        }
    }

    private static boolean mentions(String text, String rowId, List<String> shas) {
        return mentionsId(text, rowId) || mentionsSha(text, shas);
    }

    static boolean mentionsId(String text, String rowId) {
        return Pattern.compile("(?<![\\w-])" + Pattern.quote(rowId) + "(?![\\w-])").matcher(text).find();
    }

    private static boolean mentionsSha(String text, List<String> shas) {
        Matcher hex = HEX.matcher(text);
        while (hex.find()) {
            String token = hex.group();
            if (shas.stream().anyMatch(sha -> sha.length() >= 7 && (sha.startsWith(token) || token.startsWith(sha)))) {
                return true;
            }
        }
        return false;
    }
}
