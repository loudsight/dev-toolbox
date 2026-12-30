package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.BacklogCap;
import com.loudsight.syn.core.coord.BacklogEdit;
import com.loudsight.syn.core.coord.BacklogMove;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.GitRunner;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.PlanFile;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Records one new follow-up as an Open item: in the backlog file beside the coordinator plan by default, in the plan
 * with {@code --live} (handed-over work and pending owner questions). Refused while either file has uncommitted
 * changes in kb. With {@code --commit-kb} it commits what it wrote. Dry run unless {@code --apply}; never pushes.
 * Refused over the backlog cap ({@link BacklogCap}).
 *
 * <p>Runs on syn-core: Context#repoRoot for paths, Context#out for output; git through {@link GitRunner}.
 */
@Command(name = "coord-add-item", mixinStandardHelpOptions = true,
        description = "record a new follow-up in the coordinator backlog (--live: the plan) — use when a round "
                + "leaves work undone or to ask",
        footer = "Example: syn coord-add-item 'check the staging logs' --source worker --due 2026-12-15 --apply "
                + "--commit-kb")
public final class CoordAddItem implements SynCommand {

    private static final String NAME = "coord-add-item";

    @Parameters(index = "0", paramLabel = "TEXT", description = "The follow-up, in one line")
    String text = "";

    @Option(names = "--source", paramLabel = "WHO", description = "Who raised it (default: ${DEFAULT-VALUE})")
    String source = "coordinator";

    @Option(names = "--due", paramLabel = "YYYY-MM-DD", description = "coord-next lists the item from that day")
    @Nullable LocalDate due;

    @Option(names = "--after", paramLabel = "ID", split = ",",
            description = "coord-next lists the item once those entries have landed")
    List<String> after = new ArrayList<>();

    @Option(names = "--live", description = "Add to the plan: only handed-over work or a pending "
            + "owner question, marked [handed-over] or [owner]")
    boolean live;

    @Option(names = "--plan", paramLabel = "FILE", description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    @Nullable Path plan;

    @Option(names = "--apply", description = "Write the file (default: dry run)")
    boolean apply;

    @Option(names = "--commit-kb", description = "With --apply, commit the written file (nothing else) in kb; never pushes")
    boolean commitKb;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD", description = "The date on the item (default: today, UTC)")
    @Nullable LocalDate today;

    GitRunner git = GitRunner.REAL;

    /** One addition, as printed and as {@code --json} emits it. */
    record Report(String file, int line, String item, BacklogMove.Counts before, BacklogMove.Counts after,
            boolean applied, String kb) {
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
        return List.of("coordinator", "plan", "backlog", "follow-up", "add item", "open items", "undone", "coordinate");
    }

    @Override
    public int run(Context context) {
        try {
            Report report = add(context);
            context.out().emit(report, human(report));
            return ExitCodes.OK;
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln(NAME + ": REFUSED, " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
    }

    private Report add(Context context) {
        boolean mutate = apply && !context.dryRun();
        Path root = context.repoRoot();
        CoordSettings settings = CoordSettings.of(SynConfig.load(root)::get);
        BacklogEdit edit = BacklogEdit.open(plan == null ? root.resolve(settings.plan()) : plan,
                commitKb, git);
        LocalDate day = today == null ? LocalDate.now(ZoneOffset.UTC) : today;
        String item = edit.item(text, source, day, due, after, live, LedgerFile.landedIds(root, settings));
        PlanFile file = live ? edit.plan() : edit.backlog();
        BacklogMove.Added added = BacklogMove.add(file.content(), item);
        BacklogCap.Latch latch = BacklogCap.guard(settings.backlogCap(), edit.plan(), edit.backlog(), day);
        List<PlanFile> written = new ArrayList<>(List.of(file));
        if (mutate) {
            file.writeIfUnchanged(added.content());
            if (latch != null) {
                written.add(latch.write());
            }
        }
        String kbLine = edit.commit(commitKb, mutate,
                "coordinator-plan: add " + (live ? "Open" : "backlog") + " item", written.toArray(PlanFile[]::new));
        return new Report(file.path().toString(), added.line(), item, added.before(), added.after(), mutate, kbLine);
    }

    private static String human(Report report) {
        return String.join("\n",
                "item: line " + report.line() + " of " + report.file()
                        + (report.applied() ? " (written)" : " (dry run)"),
                "  " + report.item(),
                "counts: open items " + report.before().openItems() + " -> " + report.after().openItems() + ", rows "
                        + report.before().rows() + " -> " + report.after().rows(),
                "kb: " + report.kb());
    }
}
