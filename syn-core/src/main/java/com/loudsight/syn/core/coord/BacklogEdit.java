package com.loudsight.syn.core.coord;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The plan and its {@link Backlog} as {@code coord-add-item} and the backlog move edit them: both read once,
 * refused while either has uncommitted changes in kb (a commit would sweep them in), and the changed paths committed
 * alone. Never pushes. Also builds the Open item line a new follow-up becomes.
 */
public final class BacklogEdit {

    private final PlanFile plan;
    private final PlanFile backlog;
    private final PlanFile.@Nullable Kb kb;
    private final GitRunner git;

    private BacklogEdit(PlanFile plan, PlanFile backlog, PlanFile.@Nullable Kb kb, GitRunner git) {
        this.plan = plan;
        this.backlog = backlog;
        this.kb = kb;
        this.git = git;
    }

    /** Reads {@code planPath} and its backlog; with {@code commitKb} they must lie in a git repo. */
    public static BacklogEdit open(Path planPath, boolean commitKb, GitRunner git) {
        PlanFile plan = PlanFile.read(planPath.toAbsolutePath().normalize());
        PlanFile backlog = Backlog.file(plan.path());
        PlanFile.Kb kb = plan.kb(git);
        if (kb == null) {
            if (commitKb) {
                throw new CoordRowClose.Refusal("--commit-kb, but " + plan.path() + " is not in a git repo");
            }
        } else {
            refuseDirty(kb, plan.path(), git);
            refuseDirty(kb, backlog.path(), git);
        }
        return new BacklogEdit(plan, backlog, kb, git);
    }

    private static void refuseDirty(PlanFile.Kb kb, Path file, GitRunner git) {
        String inKb = PlanFile.inKb(kb, file);
        if (inKb != null && PlanFile.dirty(kb, inKb, git)) {
            throw new CoordRowClose.Refusal(file + " has uncommitted changes in kb; commit or revert them first");
        }
    }

    public PlanFile plan() {
        return plan.copy();
    }

    public PlanFile backlog() {
        return backlog.copy();
    }

    /**
     * The Open item line for a new follow-up: {@code - [ ] text (source; today)} with its gate markers. Refused for
     * text that is not one line, a gate on a {@code live} item, a {@code live} item that is neither handed over nor a
     * pending owner question, or a gate that could not work.
     */
    public String item(String text, String source, LocalDate today, @Nullable LocalDate due, List<String> after,
            boolean live, Set<String> landed) {
        refuseNotOneLine("the item text", text);
        refuseNotOneLine("--source", source);
        if (source.indexOf('(') >= 0 || source.indexOf(')') >= 0) {
            throw new CoordRowClose.Refusal("--source has no parentheses");
        }
        if (live && (due != null || !after.isEmpty())) {
            throw new CoordRowClose.Refusal("--due and --after gate a backlog item; they do not go with --live");
        }
        if (live && !LiveOnly.item(text)) {
            throw new CoordRowClose.Refusal("--live takes only handed-over work or a pending owner question: mark "
                    + "the text [handed-over], [owner] or [waiting: owner: <action>], or drop --live to add it to "
                    + "the backlog");
        }
        CoordPlan parsedPlan = CoordPlan.parse(plan.content());
        CoordPlan parsedBacklog = CoordPlan.parse(backlog.content());
        BacklogGate.refuseBad(due, after, today, Stream.of(Backlog.rowIds(parsedPlan), Backlog.rowIds(parsedBacklog),
                landed).flatMap(Set::stream).collect(Collectors.toSet()));
        return BacklogGate.set("- [ ] " + text.strip() + " (" + source.strip() + "; " + today + ")", due, after);
    }

    private static void refuseNotOneLine(String name, String value) {
        if (value.isBlank() || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new CoordRowClose.Refusal(name + " is one non-blank line");
        }
    }

    /** The commit of {@code files} as asked: made, announced for a dry run, or not requested. */
    public String commit(boolean requested, boolean mutate, String message, PlanFile... files) {
        PlanFile.Kb clone = kb;
        if (!requested || clone == null) {
            return "not requested";
        }
        List<String> paths = new ArrayList<>();
        for (PlanFile file : files) {
            String inKb = PlanFile.inKb(clone, file.path());
            if (inKb != null) {
                paths.add(inKb);
            }
        }
        if (!mutate) {
            return "would commit " + String.join(" ", paths) + " '" + message + "' (with --apply)";
        }
        return PlanFile.commit(clone, paths, message, git);
    }
}
