package com.loudsight.syn.core.coord;

import com.loudsight.syn.core.coord.CoordPlanLint.Finding;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The entry-prioritisation tag rules of {@link CoordPlanLint}: every live row says which objective ids it
 * {@code serves} (declared in the {@link ObjectiveRegistry}) and its {@code class} of service; expedite rows in flight stay within
 * {@code coord.expedite.cap}; a fixed-date row starts by its due date less estimate and buffer. Skipped entirely
 * when neither registry document was found (the missing-document warnings still appear).
 */
final class CoordTagLint {

    private static final Set<String> NOT_STARTED = Set.of(RowStatus.READY.word(), RowStatus.BLOCKED.word());
    private static final Pattern HEX_SHA = Pattern.compile("\\b(?=[0-9a-f]*\\d)[0-9a-f]{7,40}\\b");
    private static final Pattern OWNER_DATED = Pattern.compile("\\bowner \\d{4}-\\d{2}-\\d{2}\\b");
    private static final Pattern BACKTICKED = Pattern.compile("`([^`]+)`");
    private static final Pattern WORD = Pattern.compile("[\\s,;()]+");

    private CoordTagLint() {
    }

    static void check(CoordPlan plan, CoordPlan.Table table, CoordPlanLint.Environment environment,
            List<Finding> findings) {
        ObjectiveRegistry registry = environment.registry();
        findings.addAll(registry.findings());
        if (!registry.found()) {
            return;
        }
        if (registry.isEmpty()) {
            findings.add(new Finding(0, "registry-empty", "the objectives and roadmap documents declare no "
                    + "<!-- objective: <id> … --> lines yet; serves ids are not resolved until they do"));
        }
        List<EntryRow> rows = table.rows().stream().map(row -> EntryRow.of(table, row)).toList();
        Set<String> missingSettings = new TreeSet<>();
        for (EntryRow row : rows) {
            serves(row, registry, findings);
            entryClass(row, environment, missingSettings, findings);
        }
        expediteCap(rows, environment.settings().expediteCap(), findings);
        if (!missingSettings.isEmpty()) {
            findings.add(new Finding(0, "setting-missing", String.join(", ", missingSettings)
                    + " not set in .syn/config.properties; a live row needs it"));
        }
    }

    /**
     * Whether {@code why} cites a checkable reference for a new entry {@code id} of {@code plan} (the why-missing rule,
     * judged when the entry is added: a row has no why cell, it lives in the entry file).
     */
    static boolean whyCheckable(CoordPlan plan, CoordPlan.Table table, String id, String why) {
        Set<String> ids = table.rows().stream().map(row -> EntryRow.of(table, row).id()).collect(Collectors.toSet());
        return new Evidence(ids, plan.openItems()).has(id, why);
    }

    private static void serves(EntryRow row, ObjectiveRegistry registry, List<Finding> findings) {
        String serves = row.serves().replace("`", "").strip();
        if (serves.isEmpty()) {
            if (row.isLive()) {
                findings.add(new Finding(row.line(), "untagged", row.id() + " (" + row.status()
                        + ") has no serves; write obj-…/step-… ids or none in its serves cell"));
            }
        } else if (!validServes(serves)) {
            findings.add(new Finding(row.line(), "serves-bad", row.id() + " serves '" + serves
                    + "'; write comma-separated obj-…/step-… ids or none, no free text"));
        } else if (!"none".equals(serves) && !registry.isEmpty()) {
            Arrays.stream(serves.split("\\s*,\\s*")).forEach(id -> resolve(row, id, registry, findings));
        }
    }

    /** {@code none}, or comma-separated objective ids. */
    private static boolean validServes(String serves) {
        return "none".equals(serves)
                || Arrays.stream(serves.split(",", -1)).map(String::strip).allMatch(ObjectiveRegistry::isId);
    }

    /** A repo-relative path: slash-separated, not a URL, and three or more segments or a file extension. */
    private static boolean isPath(String word) {
        String token = word.endsWith(".") ? word.substring(0, word.length() - 1) : word;
        if (!token.contains("/") || token.contains("://") || token.startsWith("/")) {
            return false;
        }
        String[] segments = token.split("/", -1);
        String last = segments[segments.length - 1];
        int dot = last.indexOf('.');
        return segments.length >= 3 || (dot > 0 && dot < last.length() - 1);
    }

    private static void resolve(EntryRow row, String id, ObjectiveRegistry registry, List<Finding> findings) {
        Optional<ObjectiveRegistry.Objective> objective = registry.get(id);
        if (objective.isEmpty()) {
            findings.add(new Finding(row.line(), "serves-unresolved", row.id() + " serves " + id
                    + ", which no objectives/roadmap id line declares; fix the id or declare it"));
        } else if (row.isLive() && !"active".equals(objective.get().status())) {
            findings.add(new Finding(row.line(), "serves-inactive", row.id() + " serves " + id + " ("
                    + objective.get().status() + " at " + objective.get().where() + "); retag it or drop the row"));
        }
    }

    private static void entryClass(EntryRow row, CoordPlanLint.Environment environment, Set<String> missingSettings, List<Finding> findings) {
        if (row.entryClass().isEmpty()) {
            if (row.isLive()) {
                findings.add(new Finding(row.line(), "class-missing", row.id() + " has no class; write one of: "
                        + EntryClass.GRAMMAR));
            }
            return;
        }
        Optional<EntryClass> parsed = EntryClass.parse(row.entryClass());
        if (parsed.isEmpty()) {
            findings.add(new Finding(row.line(), "class-malformed", row.id() + " class '" + row.entryClass()
                    + "'; write one of: " + EntryClass.GRAMMAR));
            return;
        }
        if (parsed.get().kind() == EntryClass.Kind.FIXED_DATE && NOT_STARTED.contains(row.status())) {
            fixedDate(row, parsed.get(), environment, missingSettings, findings);
        }
    }

    private static void fixedDate(EntryRow row, EntryClass entryClass, CoordPlanLint.Environment environment,
            Set<String> missingSettings, List<Finding> findings) {
        var buffer = environment.settings().fixedDateBufferDays();
        if (buffer.isEmpty()) {
            missingSettings.add(CoordSettings.FIXED_DATE_BUFFER_DAYS);
            return;
        }
        LocalDate latest = entryClass.latestStart(buffer.getAsInt()).orElseThrow();
        if (environment.today().isAfter(latest)) {
            findings.add(new Finding(row.line(), "fixed-date-late-start", row.id() + " is " + row.status()
                    + " but had to start by " + latest + " (due " + entryClass.due() + " less est and buffer); "
                    + "dispatch it now or renegotiate the date"));
        }
    }

    private static void expediteCap(List<EntryRow> rows, int cap, List<Finding> findings) {
        List<EntryRow> inFlight = rows.stream()
                .filter(row -> RowStatus.inFlight(row.status()))
                .filter(row -> EntryClass.parse(row.entryClass()).map(c -> c.kind() == EntryClass.Kind.EXPEDITE).orElse(false))
                .toList();
        if (inFlight.size() > cap) {
            findings.add(new Finding(inFlight.get(cap).line(), "expedite-over-cap", inFlight.size()
                    + " expedite rows in flight (" + inFlight.stream().map(EntryRow::id).collect(Collectors.joining(", "))
                    + "), " + CoordSettings.EXPEDITE_CAP + "=" + cap + "; land or reclassify " + inFlight.get(cap).id()));
        }
    }

    /** What counts as a checkable reference in a {@code why} cell. */
    private record Evidence(Set<String> rowIds, List<CoordPlan.OpenItem> openItems) {

        boolean has(String id, String why) {
            return Arrays.stream(WORD.split(why.replace("`", " "))).anyMatch(CoordTagLint::isPath) || HEX_SHA.matcher(why).find() || OWNER_DATED.matcher(why).find()
                    || citesRow(why, id) || quotesOpenItem(why);
        }

        private boolean citesRow(String why, String self) {
            return Arrays.stream(WORD.split(why.replace("`", " ")))
                    .anyMatch(word -> !word.equals(self) && rowIds.contains(word));
        }

        private boolean quotesOpenItem(String why) {
            Matcher quote = BACKTICKED.matcher(why);
            while (quote.find()) {
                String text = quote.group(1).strip();
                if (!text.isEmpty() && openItems.stream().anyMatch(item -> item.text().contains(text))) {
                    return true;
                }
            }
            return false;
        }
    }
}
