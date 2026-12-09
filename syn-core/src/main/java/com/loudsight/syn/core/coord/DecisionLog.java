package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The coordinator's decision log ({@code coord.decisions}, default {@code kb/reports/coordinator-decisions.tsv}): one
 * tab-separated row per decision the coordinator took itself instead of asking the owner. Columns: date, id, chose,
 * because, flag-if, touches, reported (n or y). The reversible categories are a closed list: only they may be logged,
 * so "is this reversible?" is never a free judgment the coordinator can talk itself into. The categories that are
 * always asked come from {@link CoordSettings#decisionAsk()}; any other category is unknown and refused too.
 */
public final class DecisionLog {

    /** Reversible categories: the coordinator decides these and logs them. */
    public static final Set<String> REVERSIBLE = Set.of("code", "test", "refactor", "naming", "tooling", "docs", "plan");

    private DecisionLog() {
    }

    /** What may happen with a category. */
    public enum Verdict { LOG, ASK, UNKNOWN }

    /** A category the {@code ask} set names is always asked, even when it is also reversible; then a reversible one is logged. */
    public static Verdict verdict(String touches, Set<String> ask) {
        if (ask.contains(touches)) {
            return Verdict.ASK;
        }
        return REVERSIBLE.contains(touches) ? Verdict.LOG : Verdict.UNKNOWN;
    }

    /** One row, or empty when a field is blank or holds a tab or line break. */
    public static Optional<String> row(String date, String id, String chose, String because, String flagIf, String touches) {
        List<String> fields = List.of(date, id, chose, because, flagIf, touches);
        for (String field : fields) {
            if (field.isBlank() || field.contains("\t") || field.contains("\n") || field.contains("\r")) {
                return Optional.empty();
            }
        }
        return Optional.of(String.join("\t", fields) + "\tn");
    }

    /** The rows not yet reported (last column n). */
    public static List<String> unreported(List<String> lines) {
        return lines.stream().filter(DecisionLog::isUnreported).toList();
    }

    /** All lines with every unreported row marked reported. */
    public static List<String> markReported(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            out.add(isUnreported(line) ? line.substring(0, line.length() - 1) + "y" : line);
        }
        return out;
    }

    private static boolean isUnreported(String line) {
        return line.endsWith("\tn");
    }
}
