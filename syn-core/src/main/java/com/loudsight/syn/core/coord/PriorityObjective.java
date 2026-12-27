package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The plan's priority objective: the paragraph starting {@code **PRIORITY OBJECTIVE}. It outranks the dispatch order
 * ({@code coord-next} prints it first), and the handover beside the plan must carry it over: its first line under
 * {@code **Handover} (or its first line, without that header) starts {@code **Priority objective:**}
 * ({@code coord-check-plan}). The check is kept out of {@link CoordPlanLint}, so that editing commands do not refuse
 * the very edit that states a new objective before the handover is rewritten.
 */
public final class PriorityObjective {

    /** The handover file, beside the plan. */
    public static final String HANDOVER_FILE = "coordinator-handover.md";
    /** The finding code for a handover that omits the plan's priority objective. */
    public static final String OMITTED = "priority-not-handed-over";

    private static final String PLAN_MARK = "**PRIORITY OBJECTIVE";
    private static final String HANDOVER_HEADER = "**Handover";
    private static final String HANDOVER_MARK = "**Priority objective:**";

    private PriorityObjective() {
    }

    /** The plan's priority objective paragraph as written, up to the next blank line; empty when it has none. */
    public static Optional<String> of(CoordPlan plan) {
        List<String> lines = plan.lines();
        int start = startLine(lines);
        if (start < 0) {
            return Optional.empty();
        }
        List<String> paragraph = new ArrayList<>();
        for (int i = start; i < lines.size() && !lines.get(i).isBlank(); i++) {
            paragraph.add(lines.get(i));
        }
        return Optional.of(String.join("\n", paragraph));
    }

    /**
     * One {@link #OMITTED} finding, at the plan's paragraph, when {@code plan} has a priority objective and the
     * handover in {@code plansDir} exists without it; no directory or handover file, nothing to report.
     */
    public static List<CoordPlanLint.Finding> lint(CoordPlan plan, @Nullable Path plansDir) {
        int start = startLine(plan.lines());
        if (start < 0 || plansDir == null) {
            return List.of();
        }
        Path handover = plansDir.resolve(HANDOVER_FILE);
        if (!Files.isRegularFile(handover) || carries(read(handover))) {
            return List.of();
        }
        return List.of(new CoordPlanLint.Finding(start + 1, OMITTED, HANDOVER_FILE + " does not start with a '"
                + HANDOVER_MARK + "' line: copy the plan's priority objective into it"));
    }

    private static int startLine(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith(PLAN_MARK)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean carries(List<String> handover) {
        int header = 0;
        while (header < handover.size() && !handover.get(header).startsWith(HANDOVER_HEADER)) {
            header++;
        }
        return handover.stream()
                .skip(header < handover.size() ? header + 1L : 0L)
                .filter(line -> !line.isBlank())
                .findFirst()
                .filter(line -> line.startsWith(HANDOVER_MARK))
                .isPresent();
    }

    private static List<String> read(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
