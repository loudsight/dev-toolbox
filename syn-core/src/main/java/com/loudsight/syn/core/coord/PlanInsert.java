package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;

/**
 * One line inserted into a plan after a given line, every other byte kept: the new content, the unified-diff hunk
 * that shows it and the inserted line's 1-based number. The new line takes the terminator of the line before it;
 * when that line ends the file without one, the terminator goes in front instead, so no existing byte changes. Pure.
 */
record PlanInsert(String content, String diff, int line) {

    /** Inserts {@code text} (one line, no terminator) after line {@code after} (0 = at the top) of {@code plan}. */
    static PlanInsert after(CoordPlan plan, int after, String text) {
        String old = plan.render();
        List<String> raw = CoordPlan.split(old);
        int offset = raw.subList(0, after).stream().mapToInt(String::length).sum();
        String previous = after == 0 ? "" : raw.get(after - 1);
        String terminator = terminator(previous, raw);
        String insert = after > 0 && terminator(previous).isEmpty() ? terminator + text : text + terminator;
        String content = old.substring(0, offset) + insert + old.substring(offset);
        String diff = "--- plan\n+++ plan\n@@ -" + after + ",0 +" + (after + 1) + " @@\n+" + text + "\n";
        return new PlanInsert(content, diff, after + 1);
    }

    /** {@code line}'s own terminator, else the first terminator in the file, else a newline. */
    private static String terminator(String line, List<String> raw) {
        String own = terminator(line);
        if (!own.isEmpty()) {
            return own;
        }
        return raw.stream().map(PlanInsert::terminator).filter(t -> !t.isEmpty()).findFirst().orElse("\n");
    }

    private static String terminator(String line) {
        if (line.endsWith("\r\n")) {
            return "\r\n";
        }
        return line.endsWith("\n") ? "\n" : "";
    }

    /** Whether {@code updated} is {@code old} with exactly the inserted line added and every other byte unchanged. */
    boolean onlyInserted(String old) {
        List<String> raw = new ArrayList<>(CoordPlan.split(content));
        if (line < 1 || line > raw.size()) {
            return false;
        }
        String removed = raw.remove(line - 1);
        String rest = String.join("", raw);
        if (rest.equals(old)) {
            return true;
        }
        String added = rest.startsWith(old) ? rest.substring(old.length()) : "";
        return line == raw.size() + 1 && terminator(removed).isEmpty() && !added.isEmpty()
                && added.equals(terminator(added));
    }
}
