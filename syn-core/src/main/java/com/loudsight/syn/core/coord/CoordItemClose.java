package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * The plan edit and archive line {@code coord-close-item} makes, with no I/O: one Open item's line removed, every other
 * line kept byte for byte, and the item restated with its evidence for the day's done archive. The item need not name a
 * task row. A request it cannot carry out safely is a {@link CoordRowClose.Refusal}.
 */
public final class CoordItemClose {

    private static final int CHECKBOX = "- [ ] ".length();

    /** The item removed, the edited plan and the line the archive gains. */
    public record Outcome(int line, String item, String content, String archiveLine) {
    }

    private CoordItemClose() {
    }

    /**
     * Removes the one Open item {@code key} selects (its line number, or text only it contains) on {@code evidence},
     * closed on {@code day}.
     */
    public static Outcome close(CoordPlan plan, String key, String evidence, LocalDate day) {
        String shown = evidence.strip();
        if (shown.isEmpty() || shown.indexOf('\n') >= 0 || shown.indexOf('\r') >= 0) {
            throw new CoordRowClose.Refusal("--evidence is one non-blank line saying what shows the item is done");
        }
        CoordPlan.OpenItem item = select(plan, key);
        List<String> lines = new ArrayList<>(CoordPlan.split(plan.render()));
        lines.remove(item.line() - 1);
        String archived = "- " + item.text().substring(CHECKBOX).strip() + " | evidence: " + shown + " (closed " + day
                + ")";
        return new Outcome(item.line(), item.text(), String.join("", lines), archived);
    }

    /** The one checkbox Open item of {@code plan} that {@code key} selects; refused when it is not exactly one. */
    static CoordPlan.OpenItem select(CoordPlan plan, String key) {
        if (key.isBlank()) {
            throw new CoordRowClose.Refusal("name the Open item by its line number or a unique part of its text");
        }
        boolean number = key.chars().allMatch(Character::isDigit);
        List<CoordPlan.OpenItem> matched = plan.openItems().stream()
                .filter(item -> number ? key.equals(Integer.toString(item.line())) : item.text().contains(key))
                .toList();
        if (matched.size() != 1) {
            throw new CoordRowClose.Refusal("'" + key + "' matches " + matched.size() + " Open items"
                    + (matched.isEmpty() ? "" : " (lines " + String.join(", ",
                            matched.stream().map(item -> Integer.toString(item.line())).toList()) + ")")
                    + "; give the item's line number or a part of its text only it has");
        }
        CoordPlan.OpenItem found = matched.getFirst();
        if (!found.checkbox()) {
            throw new CoordRowClose.Refusal("line " + found.line() + " is not a checkbox item; nothing written");
        }
        return found;
    }
}
