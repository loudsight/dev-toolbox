package com.loudsight.syn.core.coord;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A next-action field a repo names in {@code coord.reason-field}: whether its {@code <field>: none} carries its one-line
 * reason. Pure.
 */
final class ReasonField {

    private ReasonField() {
    }

    /**
     * {@code <field>: none} as a whole word (not a {@code none|read|edit} template) that no same-line parenthesis holding
     * a letter or digit follows.
     */
    private static Pattern bareNone(String field) {
        return Pattern.compile(Pattern.quote(field) + ":[ \\t]*none(?![\\w\\\\|])(?![ \\t]*\\([^)\\r\\n]*[\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE);
    }

    /** Adds one finding when any {@code <field>: none} in the row's {@code nextAction} lacks its reason. */
    static void lint(CoordSettings settings, int line, String id, String nextAction, List<CoordPlanLint.Finding> findings) {
        settings.reasonField().ifPresent(field -> {
            if (bareNone(field).matcher(nextAction.replace("`", "")).find()) {
                findings.add(new CoordPlanLint.Finding(line, field.toLowerCase(Locale.ROOT) + "-reason-missing", id
                        + " says '" + field + ": none' with no reason in its next action: write " + field
                        + ": none (<one-line reason>)"));
            }
        });
    }
}
