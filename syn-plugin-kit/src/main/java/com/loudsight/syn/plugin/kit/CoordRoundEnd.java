package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.GitRunner;
import com.loudsight.syn.core.coord.PlanFile;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Closes a coordinator round in one call: {@code worktree-sweep --apply}, {@code coord-check-plan}, the unreported
 * {@code coord-log-decision} rows (listed; marked reported only with {@code --mark-reported}), then the kb is committed by
 * exact paths and pushed. The plan check is a gate: when it finds a defect nothing is committed or pushed and the
 * command exits 1. Only the kb is pushed, never the superproject. Under {@code --dry-run} the sweep and the commit
 * report without changing anything.
 *
 * <p>Runs on syn-core: Context#repoRoot for paths, Context#out for output; the other commands run in-process
 * ({@link InProcess}), git through {@link GitRunner}.
 */
@Command(name = "coord-round-end", mixinStandardHelpOptions = true,
        description = "sweep trees, check the plan, list unreported decisions, commit and push the kb by exact paths "
                + "— use when a round ends",
        footer = {"Examples:", "  syn coord-round-end                    (sweep, check, list, commit, push)",
            "  syn coord-round-end --mark-reported    (after the owner has been shown the decisions)",
            "  syn coord-round-end --no-push --path plans/other.md"})
public final class CoordRoundEnd implements SynCommand {

    GitRunner git = GitRunner.REAL;

    @Option(names = "--mark-reported", description = "Mark the listed decision rows reported (commit includes the log)")
    boolean markReported;

    @Option(names = "--no-push", description = "Commit the kb but do not push it")
    boolean noPush;

    @Option(names = "--path", paramLabel = "KB-PATH",
            description = "A kb-relative path to commit when changed (repeatable; default: the coord.plan and coord.decisions files)")
    List<String> paths = new ArrayList<>();

    @Option(names = "--message", paramLabel = "TEXT", defaultValue = "coord: round end",
            description = "The kb commit message (default: ${DEFAULT-VALUE})")
    String message = "coord: round end";

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public Tier tierUnder(boolean dryRun) {
        return dryRun ? Tier.READ_ONLY : tier();
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "round end", "sweep", "check plan", "decisions", "kb", "commit", "push", "coordinate");
    }

    @Override
    public int run(Context context) throws Exception {
        context.out().println("== worktree-sweep --apply");
        int sweep = InProcess.run(new WorktreeSweep(), context, "--apply");
        if (sweep != ExitCodes.OK) {
            context.out().errorln("coord-round-end: worktree-sweep exited " + sweep + "; kb not committed");
            return ExitCodes.FAILURE;
        }
        context.out().println("== coord-check-plan");
        int check = InProcess.run(new CoordCheckPlan(), context);
        if (check != ExitCodes.OK) {
            context.out().errorln("coord-round-end: coord-check-plan exited " + check + "; fix the plan, kb not committed or pushed");
            return ExitCodes.FAILURE;
        }
        context.out().println("== unreported decisions");
        int decisions = markReported
                ? InProcess.run(new CoordLogDecision(), context, "--show-new", "--mark")
                : InProcess.run(new CoordLogDecision(), context, "--show-new");
        if (decisions != ExitCodes.OK) {
            context.out().errorln("coord-round-end: coord-log-decision exited " + decisions + "; kb not committed");
            return ExitCodes.FAILURE;
        }
        try {
            return commitAndPush(context);
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln("coord-round-end: REFUSED, " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (CoordSettings.Malformed e) {
            context.out().errorln("coord-round-end: malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
    }

    private int commitAndPush(Context context) {
        CoordSettings settings = CoordSettings.of(SynConfig.load(context.repoRoot())::get);
        context.out().println("== kb");
        PlanFile.Kb clone = PlanFile.read(context.repoRoot().resolve(settings.plan()).toAbsolutePath().normalize()).kb(git);
        if (clone == null) {
            context.out().errorln("coord-round-end: the plan " + settings.plan() + " is not in a git repo");
            return ExitCodes.FAILURE;
        }
        Path kb = clone.dir();
        List<String> changed = changedPaths(kb, defaultPaths(context, settings, clone));
        if (context.dryRun()) {
            context.out().println("would commit " + (changed.isEmpty() ? "nothing" : String.join(", ", changed))
                    + (noPush ? "" : " and push the kb"));
            return ExitCodes.OK;
        }
        if (changed.isEmpty()) {
            context.out().println("nothing to commit in kb");
        } else if (!commit(context, kb, changed)) {
            return ExitCodes.FAILURE;
        }
        return noPush ? ExitCodes.OK : push(context, kb);
    }

    /** The candidate kb paths (kb-relative) that have uncommitted changes. */
    private List<String> changedPaths(Path kb, List<String> defaults) {
        List<String> candidates = paths.isEmpty() ? defaults : paths;
        return candidates.stream().filter(path -> !git.run(kb, "status", "--porcelain", "--", path).stdout().isBlank()).toList();
    }

    /** The plan and the decision log, kb-relative (the log only when it lies in the plan's clone). */
    private static List<String> defaultPaths(Context context, CoordSettings settings, PlanFile.Kb clone) {
        List<String> defaults = new ArrayList<>(List.of(clone.plan()));
        String decisions = PlanFile.inKb(clone, context.repoRoot().resolve(settings.decisions()));
        if (decisions != null) {
            defaults.add(decisions);
        }
        return defaults;
    }

    private boolean commit(Context context, Path kb, List<String> changed) {
        List<String> add = new ArrayList<>(List.of("add", "--"));
        add.addAll(changed);
        git.run(kb, null, add);
        List<String> commit = new ArrayList<>(List.of("commit", "-q", "-m", message, "--"));
        commit.addAll(changed);
        if (!git.run(kb, null, commit).ok()) {
            context.out().errorln("coord-round-end: the kb commit failed (paths: " + String.join(", ", changed) + ")");
            return false;
        }
        context.out().println("committed " + git.run(kb, "rev-parse", "--short", "HEAD").stdout().strip() + ": " + String.join(", ", changed));
        return true;
    }

    private int push(Context context, Path kb) {
        if (!git.run(kb, "push", "-q").ok()) {
            context.out().errorln("coord-round-end: git -C " + kb + " push failed; the kb commit is kept locally");
            return ExitCodes.FAILURE;
        }
        context.out().println("pushed kb");
        return ExitCodes.OK;
    }
}
