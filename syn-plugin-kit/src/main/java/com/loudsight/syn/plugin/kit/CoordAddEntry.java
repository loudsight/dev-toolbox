package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.Backlog;
import com.loudsight.syn.core.coord.BacklogCap;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.EntryAdd;
import com.loudsight.syn.core.coord.EntryFiles;
import com.loudsight.syn.core.coord.GitRunner;
import com.loudsight.syn.core.coord.PlanFile;
import com.loudsight.syn.core.coord.TagEnvironment;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Adds one {@code ready} entry to the coordinator plan ({@link EntryAdd}): the row goes after the entries table's last
 * row, every other byte kept. An entry with no {@code --serves} is refused (exit 4, listing the valid ids); one with no
 * {@code --class} is not written as a row; it is
 * parked as an Open item in the {@link Backlog} instead and the command exits 4. Other refusals (a row that is neither
 * handed over ({@code [handed-over]} in the goal) nor waiting on the owner ({@code --blocked-by 'owner: ...'}) nor
 * named as a blocker by a row of the plan, an id in the plan or the backlog, unresolved serves id, enabler or expedite without a checkable why, unknown module path, a header without
 * the tag columns, the file to write dirty in kb or changed since it was read) exit 4 naming the fix; malformed
 * arguments exit 2. Dry run unless {@code --apply}; {@code --commit-kb} commits the written paths alone in kb and never
 * pushes. {@code --json} is syn's global flag.
 * A row or a parked item over the backlog cap ({@link BacklogCap}) is refused and nothing is written.
 */
@Command(name = "coord-add-entry", mixinStandardHelpOptions = true,
        description = "add one tagged ready entry to the coordinator plan (dry run by default) — use when queueing new "
                + "coordinator work",
        footer = "Example: syn coord-add-entry T-FOO --goal '[handed-over] fix x'--verify 'mvn -o verify' --modules build/syn "
                + "--class enabler --serves obj-revenue --why 'owner 2026-11-20' --apply --commit-kb")
public final class CoordAddEntry implements SynCommand {

    private static final String NAME = "coord-add-entry";

    @Parameters(index = "0", paramLabel = "ID", description = "The new entry id, e.g. T-FOO")
    String id = "";

    @Option(names = "--goal", required = true, paramLabel = "TEXT", description = "What the entry delivers; starts "
            + "[handed-over] for handed-over work")
    String goal = "";

    @Option(names = "--verify", required = true, paramLabel = "TEXT", description = "How its result is verified")
    String verify = "";

    @Option(names = "--modules", required = true, paramLabel = "a,b|-",
            description = "Repo-relative paths it touches, kb, host:<env>, or -")
    String modules = "-";

    @Mixin
    EntryTagOptions tags = new EntryTagOptions();

    @Option(names = "--next-action", paramLabel = "TEXT", description = "The next action (default: -)")
    @Nullable String nextAction;


    @Option(names = "--plan", paramLabel = "FILE",
            description = "The plan (default: coord.plan, kb/plans/coordinator-plan.md under the repo root)")
    @Nullable Path plan;

    @Option(names = "--today", paramLabel = "YYYY-MM-DD", description = "The day date rules are judged on (default: today, UTC)")
    @Nullable LocalDate today;

    @Option(names = "--apply", description = "Write the plan, or the backlog for a parked entry (default: dry run)")
    boolean apply;

    @Option(names = "--commit-kb", description = "With --apply, commit the written paths (and nothing else) in kb; never pushes")
    boolean commitKb;

    GitRunner git = GitRunner.REAL;

    /** Runs between the read and the compare-and-swap write; a test seam for a concurrent edit. */
    Runnable beforeWrite = () -> { };

    /** One run, as printed and as {@code --json} emits it. */
    record Report(String outcome, String id, int line, String row, String openItem, String diff, boolean applied,
            String kb, String reason, String entryFile, String file) {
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
        return List.of("coordinator", "plan", "add entry", "queue", "serves", "class", "park", "open items",
                "coordinate");
    }

    @Override
    public int run(Context context) {
        try {
            return add(context);
        } catch (EntryAdd.Malformed e) {
            context.out().errorln(NAME + ": " + e.getMessage());
            return ExitCodes.USAGE;
        } catch (CoordSettings.Malformed e) {
            context.out().errorln(NAME + ": malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        } catch (CoordRowClose.Refusal e) {
            return refused(context, String.valueOf(e.getMessage()));
        }
    }

    private int refused(Context context, String reason) {
        if (context.json()) {
            context.out().emit(new Report("refused", id, 0, "", "", "", false, "not requested", reason, "", ""), "");
        }
        context.out().errorln(NAME + ": REFUSED, " + reason);
        return ExitCodes.REFUSED;
    }

    private int add(Context context) {
        EntryAdd.Request request = new EntryAdd.Request(id, goal, verify, modules, tags.entryClass, tags.due,
                tags.estimate, tags.serves, tags.why, tags.blockedBy, nextAction);
        EntryAdd.validate(request);
        Path root = context.repoRoot();
        boolean mutate = apply && !context.dryRun();
        CoordSettings settings = CoordSettings.of(SynConfig.load(root)::get);
        PlanFile planFile = PlanFile.read(planPath(root, settings));
        PlanFile.Kb kb = checkedKb(context, planFile, mutate);
        PlanFile backlog = Backlog.file(planFile.path());
        EntryAdd.Outcome outcome = EntryAdd.add(CoordPlan.parse(planFile.content()),
                CoordPlan.parse(backlog.content()), request, checks(root, settings));
        boolean parked = outcome.kind() == EntryAdd.Kind.PARKED;
        BacklogCap.Latch latch = BacklogCap.guard(settings.backlogCap(), planFile, backlog, day());
        PlanFile target = parked ? backlog : planFile;
        if (parked) {
            refuseDirty(context, kb, backlog.path(), mutate);
        }
        outcome.warnings().forEach(warning -> context.out().errorln("warning: " + warning));
        Path entryFile = entryFile(planFile, outcome);
        if (mutate) {
            beforeWrite.run();
            write(target, outcome, entryFile);
            if (latch != null) {
                latch.write();
            }
        }
        List<Path> written = new ArrayList<>(List.of(target.path()));
        if (entryFile != null) {
            written.add(entryFile);
        }
        if (latch != null) {
            written.add(latch.path());
        }
        Report report = report(outcome, mutate, commitKb(kb, outcome, written, mutate), entryFile, target);
        context.out().emit(report, human(report));
        if (outcome.kind() == EntryAdd.Kind.PARKED) {
            context.out().errorln(NAME + ": REFUSED, " + id + " names no class (--class); "
                    + (mutate ? "parked as an Open item in the backlog"
                            : "would park it as an Open item in the backlog (with --apply)"));
            return ExitCodes.REFUSED;
        }
        return ExitCodes.OK;
    }

    private Path planPath(Path root, CoordSettings settings) {
        return (plan == null ? root.resolve(settings.plan()) : plan).toAbsolutePath().normalize();
    }

    /** The plan's kb clone; a dirty plan is refused unless this is a dry run. */
    private PlanFile.@Nullable Kb checkedKb(Context context, PlanFile planFile, boolean mutate) {
        PlanFile.Kb kb = planFile.kb(git);
        refuseDirty(context, kb, planFile.path(), mutate);
        if (commitKb && kb == null) {
            throw new CoordRowClose.Refusal("--commit-kb, but " + planFile.path() + " is not in a git repo");
        }
        return kb;
    }

    /** Refuses a file with uncommitted changes in kb; a dry run only warns. */
    private void refuseDirty(Context context, PlanFile.@Nullable Kb kb, Path file, boolean mutate) {
        String inKb = kb == null ? null : PlanFile.inKb(kb, file);
        if (kb == null || inKb == null || !PlanFile.dirty(kb, inKb, git)) {
            return;
        }
        if (mutate) {
            throw new CoordRowClose.Refusal(file + " has uncommitted changes in kb; commit or revert them first");
        }
        context.out().errorln("warning: " + file + " has uncommitted changes in kb; --apply would refuse");
    }

    private LocalDate day() {
        return today == null ? LocalDate.now(Clock.systemUTC()) : today;
    }

    private EntryAdd.Checks checks(Path root, CoordSettings settings) {
        return new EntryAdd.Checks(TagEnvironment.readRegistry(root, settings), day(), module -> exists(root, module));
    }

    private static boolean exists(Path root, String module) {
        try {
            return !Path.of(module).isAbsolute() && Files.exists(root.resolve(module));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /**
     * The entry file a new row needs (beside the plan), or null when there is none to write. Refused
     * when a file is already there (an orphan or another writer's).
     */
    private static @Nullable Path entryFile(PlanFile planFile, EntryAdd.Outcome outcome) {
        String cell = outcome.entryFile();
        if (cell == null) {
            return null;
        }
        Path file = EntryFiles.resolve(Objects.requireNonNull(planFile.path().getParent(), "absolute path"), cell);
        if (file == null) {
            throw new CoordRowClose.Refusal("the entry file " + cell + " lies outside the plan's directory");
        }
        if (Files.exists(file)) {
            throw new CoordRowClose.Refusal(file + " already exists (an orphan entry file?); remove or rename it first");
        }
        return file;
    }

    /** Creates the entry file (never over another), then the target; a target changed in between undoes the file. */
    private static void write(PlanFile planFile, EntryAdd.Outcome outcome, @Nullable Path entryFile) {
        if (entryFile == null) {
            planFile.writeIfUnchanged(outcome.content());
            return;
        }
        try {
            Files.createDirectories(Objects.requireNonNull(entryFile.getParent(), "absolute path"));
            Files.writeString(entryFile, String.valueOf(outcome.entryContent()), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            planFile.writeIfUnchanged(outcome.content());
        } catch (RuntimeException e) {
            try {
                Files.deleteIfExists(entryFile);
            } catch (IOException ignored) {
                // the plan error is the one to report
            }
            throw e;
        }
    }

    private String commitKb(PlanFile.@Nullable Kb kb, EntryAdd.Outcome outcome, List<Path> written, boolean mutate) {
        if (!commitKb || kb == null) {
            return "not requested";
        }
        String verb = outcome.kind() == EntryAdd.Kind.PARKED ? "park " : "add ";
        String message = "coordinator-plan: " + verb + id;
        List<String> paths = written.stream().map(file -> PlanFile.inKb(kb, file)).filter(Objects::nonNull).toList();
        if (!mutate) {
            return "would commit " + String.join(" ", paths) + " '" + message + "' (with --apply)";
        }
        return PlanFile.commit(kb, paths, message, git);
    }

    private Report report(EntryAdd.Outcome outcome, boolean mutate, String kbLine, @Nullable Path entryFile,
            PlanFile target) {
        String kind = outcome.kind() == EntryAdd.Kind.PARKED ? "parked" : "added";
        return new Report(kind, id, outcome.line(), outcome.row(), outcome.openItem(), outcome.diff(), mutate, kbLine,
                "", entryFile == null ? "" : entryFile.toString(), target.path().toString());
    }

    private static String human(Report report) {
        List<String> lines = new ArrayList<>();
        String where = report.applied() ? " (written)" : " (dry run)";
        if ("parked".equals(report.outcome())) {
            lines.add("entry: " + report.id() + " parked, no row; Open item at line " + report.line() + " of "
                    + report.file() + where);
            lines.add("open item: " + report.openItem());
        } else {
            lines.add("entry: " + report.id() + " added at line " + report.line() + where);
            lines.add("row: " + report.row());
            if (!report.entryFile().isEmpty()) {
                lines.add("entry file: " + report.entryFile() + (report.applied() ? " (written)" : " (dry run)"));
            }
        }
        lines.add(report.diff().stripTrailing());
        lines.add("kb: " + report.kb());
        return String.join("\n", lines);
    }
}
