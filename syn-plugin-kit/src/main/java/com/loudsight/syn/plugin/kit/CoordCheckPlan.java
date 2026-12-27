package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordPlanLint;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.GitPlanEnvironment;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.PriorityObjective;
import com.loudsight.syn.core.coord.TagEnvironment;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Lints the coordinator plan ({@code coord.plan}, default {@code kb/plans/coordinator-plan.md}). The plan is hand-edited every round and
 * drifted: rows left with statuses outside the skill's set, landed rows whose sha column names a pre-rebase commit,
 * Open items without a date, duplicated rows, stale handovers. Prints one
 * finding per line ({@code line N: code: detail}) and nothing else; exits 1 when it finds any. A {@code landed} or
 * {@code dropped} row still in the table ({@code finished-row}) and a ticked Open item ({@code open-item-ticked})
 * are defects: finished items leave the plan in the session that closes them. Warnings
 * ({@link CoordPlanLint#WARNINGS}) go to stderr as {@code warning: line N: code: detail} and do not fail the check.
 * Task tags ({@code serves}, {@code class}, {@code why}) are checked against the objective ids declared in the
 * {@code coord.objectives} and {@code coord.roadmap} documents; a malformed {@code coord.*} setting exits 2. A plan over {@code coord.plan.max-bytes} (default 40000) is a defect
 * ({@code plan-too-large}), as is a handover beside the plan that omits the plan's priority objective
 * ({@link PriorityObjective}). A ready row that says {@code reviewer: none} must give the one-line reason in its next
 * action. Read-only; the parser it uses ({@link CoordPlan}) is the one {@code coord-close-row} edits through.
 *
 */
@Command(name = "coord-check-plan", mixinStandardHelpOptions = true,
        description = "list the coordinator plan's structural defects, one per line — use when editing or "
                + "resuming kb/plans/coordinator-plan.md")
public final class CoordCheckPlan implements SynCommand {

    @Parameters(arity = "0..1", paramLabel = "PLAN",
            description = "The plan file (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    private @Nullable Path plan;

    @Option(names = "--repo", paramLabel = "DIR",
            description = "The git repo landed shas are looked up in (default: the repo root)")
    private @Nullable Path repo;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD",
            description = "The day date rules are judged on (default: today, UTC)")
    private @Nullable LocalDate today;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "lint", "task table", "open items", "handover", "coordinate");
    }

    @Override
    public int run(Context context) {
        Path root = context.repoRoot();
        CoordSettings settings;
        try {
            settings = CoordSettings.of(SynConfig.load(root)::get);
        } catch (CoordSettings.Malformed e) {
            context.out().errorln("coord-check-plan: malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
        Path file = plan == null ? root.resolve(settings.plan()) : plan;
        if (!Files.isRegularFile(file)) {
            context.out().errorln("coord-check-plan: no plan file at " + file);
            return ExitCodes.USAGE;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            context.out().errorln("coord-check-plan: cannot read " + file + ": " + e.getMessage());
            return ExitCodes.FAILURE;
        }
        Path repoDir = repo == null ? root : repo;
        GitPlanEnvironment git = new GitPlanEnvironment(repoDir, root);
        if (!git.hasRepo()) {
            context.out().errorln("warning: no git repo at " + repoDir + "; landed shas not checked");
        }
        LocalDate day = today == null ? LocalDate.now(Clock.systemUTC()) : today;
        TagEnvironment environment = new TagEnvironment(git, day, TagEnvironment.readRegistry(root, settings), settings,
                LedgerFile.landedIds(root, settings));
        CoordPlan parsed = CoordPlan.parse(content);
        Path directory = file.toAbsolutePath().getParent();
        List<CoordPlanLint.Finding> findings = new ArrayList<>(CoordPlanLint.lint(parsed, environment, directory));
        findings.addAll(PriorityObjective.lint(parsed, directory));
        return report(context, findings, reportTooLarge(context, content, settings));
    }

    private static int report(Context context, List<CoordPlanLint.Finding> findings, boolean tooLarge) {
        findings.stream().filter(CoordPlanLint.Finding::warning)
                .forEach(finding -> context.out().errorln("warning: " + finding));
        List<CoordPlanLint.Finding> defects = findings.stream().filter(finding -> !finding.warning()).toList();
        defects.forEach(finding -> context.out().println(finding.toString()));
        return defects.isEmpty() && !tooLarge ? ExitCodes.OK : ExitCodes.FAILURE;
    }

    /** Prints the {@code plan-too-large} defect when the plan exceeds {@code coord.plan.max-bytes}; returns whether it did. */
    private static boolean reportTooLarge(Context context, String content, CoordSettings settings) {
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (bytes <= settings.planMaxBytes()) {
            return false;
        }
        context.out().println(new CoordPlanLint.Finding(0, "plan-too-large", bytes + " bytes exceeds "
                + CoordSettings.PLAN_MAX_BYTES + "=" + settings.planMaxBytes()
                + ": move finished Open items out of the plan, to an archive").toString());
        return true;
    }
}
