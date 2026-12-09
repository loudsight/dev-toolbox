package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordItemClose;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.DoneArchive;
import com.loudsight.syn.core.coord.GitRunner;
import com.loudsight.syn.core.coord.PlanFile;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Closes one finished Open item of the coordinator plan ({@code coord.plan}): removes its line and
 * saves one line with the evidence to {@code archive/coordinator-done.md} beside the plan. Finished items piled up in
 * the plan while removing them was a separate hand sweep, so the session that finishes an item closes it with one
 * command. The item need not name a task row ({@code coord-close-row --evidence} only reaches items that name the row
 * it closes, and does not archive them). The archive holds the items of one session only: the first
 * close of another session replaces it, later ones add to it ({@link DoneArchive}). The session is {@code --session},
 * else {@code CLAUDE_CODE_SESSION_ID}, which a session's subagents inherit in whichever tree they run; refused without
 * one. Refused too while the plan or the archive has uncommitted changes in kb. With {@code --commit-kb} it commits
 * those two paths alone. Dry run unless {@code --apply}; never pushes.
 *
 * <p>Runs on syn-core: Context#repoRoot for paths, Context#out for output; git through {@link GitRunner}.
 */
@Command(name = "coord-close-item", mixinStandardHelpOptions = true,
        description = "move a finished coordinator-plan Open item to the session's done archive with evidence — use "
                + "when an Open item is verified done",
        footer = {"The archive is archive/coordinator-done.md beside the plan and holds one coordinator session's items: "
                + "another session's first close replaces it.",
            "Example: syn coord-close-item 'rotate the token' --evidence 'verifier: 40 tests pass' --apply --commit-kb"})
public final class CoordCloseItem implements SynCommand {

    @Parameters(index = "0", paramLabel = "ITEM", description = "The Open item: its line number in the plan, or a part "
            + "of its text that only it has")
    String item = "";

    @Option(names = "--evidence", paramLabel = "TEXT", required = true, description = "What shows it is done, in one "
            + "line: a sha, a test line, the owner's decision")
    String evidence = "";

    @Option(names = "--plan", paramLabel = "FILE", description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    @Nullable Path plan;

    @Option(names = "--apply", description = "Write the plan and the archive (default: dry run)")
    boolean apply;

    @Option(names = "--commit-kb", description = "With --apply, commit the plan and the archive (nothing else) in kb; never pushes")
    boolean commitKb;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD", description = "The close date on the saved line (default: today, UTC)")
    @Nullable LocalDate today;

    @Option(names = "--session", paramLabel = "ID", description = "The coordinator session closing the item; the archive "
            + "holds one session's items (default: $CLAUDE_CODE_SESSION_ID)")
    @Nullable String session;

    GitRunner git = GitRunner.REAL;

    Supplier<@Nullable String> environmentSession = () -> System.getenv("CLAUDE_CODE_SESSION_ID");

    /** One close, as printed and as {@code --json} emits it. */
    record Report(int line, String item, String archive, DoneArchive.Change change, String session, String replaced,
            String archiveLine, boolean applied, String kb) {
    }

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public Tier tierUnder(boolean dryRun) {
        return dryRun || !apply ? Tier.READ_ONLY : tier();
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "open items", "close item", "done archive", "evidence", "finished",
                "coordinate");
    }

    @Override
    public int run(Context context) {
        try {
            Report report = close(context);
            context.out().emit(report, human(report));
            return ExitCodes.OK;
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln("coord-close-item: REFUSED, " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (CoordSettings.Malformed e) {
            context.out().errorln("coord-close-item: malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
    }

    private Report close(Context context) {
        boolean mutate = apply && !context.dryRun();
        Path file = (plan == null ? context.repoRoot().resolve(CoordSettings.of(SynConfig.load(context.repoRoot())::get).plan()) : plan)
                .toAbsolutePath().normalize();
        PlanFile planFile = PlanFile.read(file);
        LocalDate day = today == null ? LocalDate.now(ZoneOffset.UTC) : today;
        CoordItemClose.Outcome outcome = CoordItemClose.close(CoordPlan.parse(planFile.content()), item, evidence, day);
        String closing = DoneArchive.session(session, environmentSession.get());
        Path path = DoneArchive.beside(file);
        PlanFile.Kb kb = checkedKb(planFile, path);
        DoneArchive archive = DoneArchive.open(path, closing);
        if (mutate) {
            planFile.writeIfUnchanged(outcome.content());
            archive.write(outcome.archiveLine());
        }
        return new Report(outcome.line(), outcome.item(), path.toString(), archive.change(), closing, archive.held(),
                outcome.archiveLine(), mutate, commitKb(kb, path, outcome.line(), mutate));
    }

    /**
     * The kb clone holding the plan, refused when the plan or the archive is dirty there (the commit would sweep the
     * edits in) or {@code --commit-kb} has no repo to commit in.
     */
    private PlanFile.@Nullable Kb checkedKb(PlanFile planFile, Path archive) {
        PlanFile.Kb kb = planFile.kb(git);
        if (kb == null) {
            if (commitKb) {
                throw new CoordRowClose.Refusal("--commit-kb, but " + planFile.path() + " is not in a git repo");
            }
            return null;
        }
        if (PlanFile.dirty(kb, git)) {
            throw new CoordRowClose.Refusal(planFile.path() + " has uncommitted changes in kb; commit or revert them first");
        }
        String inKb = PlanFile.inKb(kb, archive);
        if (inKb != null && PlanFile.dirty(kb, inKb, git)) {
            throw new CoordRowClose.Refusal(archive + " has uncommitted changes in kb; commit or revert them first");
        }
        return kb;
    }

    private String commitKb(PlanFile.@Nullable Kb kb, Path archive, int line, boolean mutate) {
        if (!commitKb || kb == null) {
            return "not requested";
        }
        List<String> paths = List.of(kb.plan(), Objects.requireNonNull(PlanFile.inKb(kb, archive), "beside the plan"));
        String message = "coordinator-plan: close Open item at line " + line;
        if (!mutate) {
            return "would commit " + String.join(" ", paths) + " '" + message + "' (with --apply)";
        }
        return PlanFile.commit(kb, paths, message, git);
    }

    private static String human(Report report) {
        return String.join("\n",
                "item: line " + report.line() + (report.applied() ? " removed" : " would be removed (dry run)"),
                "  " + report.item(),
                "archive: " + change(report),
                "  " + report.archiveLine(),
                "kb: " + report.kb());
    }

    private static String change(Report report) {
        boolean done = report.applied();
        String file = report.archive() + " for session " + report.session();
        return switch (report.change()) {
            case START -> (done ? "started " : "would start ") + file;
            case APPEND -> (done ? "appended to " : "would append to ") + file;
            case REPLACE -> (done ? "replaced " : "would replace ") + file + ", dropping session " + report.replaced()
                    + "'s items";
        };
    }
}
