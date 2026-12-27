package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.Backlog;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.coord.DoneArchive;
import com.loudsight.syn.core.coord.EntryFiles;
import com.loudsight.syn.core.coord.EntryRow;
import com.loudsight.syn.core.coord.GitPlanEnvironment;
import com.loudsight.syn.core.coord.GitRunner;
import com.loudsight.syn.core.coord.LandedLedger;
import com.loudsight.syn.core.coord.LedgerClose;
import com.loudsight.syn.core.coord.LedgerFile;
import com.loudsight.syn.core.coord.PlanFile;
import com.loudsight.syn.core.coord.Unblocked;
import com.loudsight.syn.core.worktree.TreeRemoval;
import com.loudsight.syn.core.worktree.TreeSweep;
import com.loudsight.syn.core.worktree.WorktreeSettings;
import com.loudsight.syn.core.worktree.Worktrees;
import com.loudsight.syn.core.coord.RowStatus;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Closes one row of the coordinator plan ({@code coord.plan}) after it landed or was dropped. Hand
 * closes left the plan wrong in the same few ways: sha columns naming the
 * pre-rebase commit, landed rows kept as {@code running}, Open items about a landed row never removed, landed trees never
 * swept. This deletes the row (and a pointer row's entry file): a finished row leaves the plan in the session that
 * closes it. While another row or an Open item no {@code --evidence} removes still names it, the close is not refused
 * but the row is kept, with its status and branch sha set and what names it listed; run again once that is resolved, or
 * pass {@code --force}. The sha is resolved from the tree's HEAD by subject and patch-id when not given. It reports
 * whether that sha is on {@code origin/<branch>} (local refs, no fetch), removes Open items naming the row only for those
 * given {@code --evidence} (each saved with its evidence to the
 * session's done archive, {@link DoneArchive}), removes the row's tree only when it is landed, clean, idle and old enough, deletes uncited
 * deploy logs older than 14 days and test-session cookie jars, appends the landed entry to the landed ledger
 * ({@code coord.ledger}; compare-and-swap, never twice for the same entry and sha; {@code --reopen} with
 * {@code --status dropped} appends a {@code reopened} marker instead, and for a row an earlier close deleted does only
 * that), lists the entries the landing unblocks, and with {@code --commit-kb} commits the plan path (and the ledger,
 * when it is in the same kb clone, and a deleted entry file) alone in kb. Dry run unless {@code --apply}. It never
 * pushes, never removes a dropped row's tree and never rewrites the Handover.
 *
 * <p>Runs on syn-core: Context#repoRoot for paths, Context#out for output; git through {@link GitRunner}.
 */
@Command(name = "coord-close-row", mixinStandardHelpOptions = true,
        description = "delete a landed or dropped coordinator-plan row (kept while named) and clean up after it — use "
                + "when a coordinator row completes",
        footer = "Example: syn coord-close-row T-FOO --tree ../wt/agent-x/repo --evidence 12='verifier: 40 tests pass' --apply --commit-kb")
public final class CoordCloseRow implements SynCommand {

    private static final Pattern HEX = Pattern.compile("[0-9a-f]{7,40}");
    private static final Pattern EXTERNAL_REPO = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final long LOG_AGE_DAYS = 14;
    private static final int SHORT = 8;

    @Parameters(index = "0", paramLabel = "ROW-ID", description = "The task-table id, e.g. T-FOO")
    String rowId = "";

    @Option(names = "--sha", paramLabel = "SHA", description = "The landed commit on master (default: the tree HEAD's "
            + "master commit, matched by subject and patch-id, or the row's sha cell)")
    @Nullable String sha;

    @Option(names = "--external-repo", paramLabel = "OWNER/NAME", description = "With --sha: the row landed in another "
            + "repo (a public kit); the sha is not looked up here, only checked to be 7-40 lowercase hex, and the sha "
            + "cell and ledger line record OWNER/NAME@SHA")
    @Nullable String externalRepo;

    @Option(names = "--tree", paramLabel = "PATH", description = "The row's tree (default: the row's tree cell)")
    @Nullable Path tree;

    @Option(names = "--status", paramLabel = "STATUS", description = "landed (default) or dropped; a dropped row's tree is never removed")
    String status = RowStatus.LANDED.word();

    @Option(names = "--evidence", paramLabel = "ITEM=TEXT", description = "Remove the Open item at line ITEM (or whose "
            + "text contains ITEM) on this evidence; repeatable. Items without evidence are only listed")
    Map<String, String> evidence = new LinkedHashMap<>();

    @Option(names = "--plan", paramLabel = "FILE", description = "The plan (default: the coord.plan setting)")
    @Nullable Path plan;

    @Option(names = "--force", description = "Delete the row even when another row (its blocked-by or any cell) or an "
            + "Open item still names it (default: keep it, marked, and say what names it)")
    boolean force;

    @Mixin
    Writes writes = new Writes();

    @Option(names = "--today", paramLabel = "YYYY-MM-DD", description = "The close and ledger date (default: today, UTC)")
    @Nullable LocalDate today;

    @Mixin
    ServesEscape escape = new ServesEscape();

    @Option(names = "--reopen", description = "With --status dropped: a landed entry was dropped or reverted")
    boolean reopen;

    GitRunner git = GitRunner.REAL;

    /** The branch work lands on ({@code worktree.branch}); set from the settings when a close starts. */
    private String branch = "master";

    /** The name of the checkout inside a sandbox (the main tree's directory name); set when a close starts. */
    private String treeName = "";

    /** What the close writes: {@code --apply} and {@code --commit-kb}. */
    static final class Writes {

        @Option(names = "--apply", description = "Write the plan, remove the tree and delete the files (default: dry run)")
        boolean apply;

        @Option(names = "--commit-kb", description = "With --apply, commit the plan path and the ledger (nothing else) in kb; never pushes")
        boolean commitKb;

        /** The session whose done archive keeps the removed Open items. */
        Supplier<@Nullable String> environmentSession = () -> System.getenv("CLAUDE_CODE_SESSION_ID");
    }

    /** {@code --serves none --reason TEXT}: the explicit excuse for a landed row that names no objective. */
    static final class ServesEscape {

        @Option(names = "--serves", paramLabel = "none", description = "Only 'none': close a landed row that names no "
                + "objective anyway, with --reason; counted apart by coord-report-serves (default: such a close is refused)")
        @Nullable String serves;

        @Option(names = "--reason", paramLabel = "TEXT", description = "With --serves none: why the row serves no objective")
        @Nullable String reason;
    }

    /** One close, as printed and as {@code --json} emits it. */
    record Report(String row, String oldStatus, String newStatus, String sha, String pushed, boolean applied, int added,
            int removed, String diff, List<String> ticked, List<String> needsEvidence, List<String> dependants,
            List<String> lint, List<String> mainDirty, String trees, List<String> files, String kb, String ledger,
            List<String> unblocked) {
    }

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public Tier tierUnder(boolean dryRun) {
        return dryRun || !writes.apply ? Tier.READ_ONLY : tier();
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "plan", "close row", "landed", "dropped", "open items", "sweep tree", "coordinate",
                "cleanup");
    }

    @Override
    public int run(Context context) {
        if (!RowStatus.finished(status)) {
            context.out().errorln("coord-close-row: --status is landed or dropped, not " + status);
            return ExitCodes.USAGE;
        }
        if (reopen && !"dropped".equals(status)) {
            context.out().errorln("coord-close-row: --reopen goes with --status dropped (a landed entry dropped or reverted)");
            return ExitCodes.USAGE;
        }
        String servesProblem = servesProblem();
        if (servesProblem != null) {
            context.out().errorln("coord-close-row: " + servesProblem);
            return ExitCodes.USAGE;
        }
        String externalProblem = externalProblem();
        if (externalProblem != null) {
            context.out().errorln("coord-close-row: " + externalProblem);
            return ExitCodes.USAGE;
        }
        try {
            Report report = close(context);
            context.out().emit(report, human(report));
            return ExitCodes.OK;
        } catch (LedgerClose.ServesRequired e) {
            context.out().errorln("coord-close-row: REFUSED, " + e.getMessage());
            return ExitCodes.REFUSED;
        } catch (CoordRowClose.Refusal e) {
            context.out().errorln("coord-close-row: REFUSED, " + e.getMessage());
            return ExitCodes.FAILURE;
        } catch (CoordSettings.Malformed | LandedLedger.Malformed e) {
            context.out().errorln("coord-close-row: " + e.getMessage());
            return ExitCodes.USAGE;
        }
    }

    /** Why {@code --serves}/{@code --reason} cannot be used as given, or null when they are absent or well formed. */
    private @Nullable String servesProblem() {
        String serves = escape.serves;
        String reason = escape.reason;
        if (serves == null && reason == null) {
            return null;
        }
        if (serves == null || !"none".equals(serves.strip())) {
            return "--serves takes only 'none' (with --reason); the row's own serves cell names real objectives";
        }
        if (reason == null || reason.isBlank()) {
            return "--serves none needs --reason \"<text>\"";
        }
        return null;
    }

    /** Why {@code --external-repo} cannot be used as given, or null when it is absent or well formed. */
    private @Nullable String externalProblem() {
        if (externalRepo == null) {
            return null;
        }
        if (!EXTERNAL_REPO.matcher(externalRepo).matches()) {
            return "--external-repo is OWNER/NAME, not " + externalRepo;
        }
        if (sha == null || !HEX.matcher(sha).matches()) {
            return "--external-repo needs --sha as 7-40 lowercase hex, not " + (sha == null ? "nothing" : sha);
        }
        if (!RowStatus.LANDED.is(status)) {
            return "--external-repo goes with --status landed";
        }
        return null;
    }

    private Report close(Context context) {
        Path main = Worktrees.mainTree(context);
        boolean mutate = writes.apply && !context.dryRun();
        CoordSettings settings = CoordSettings.of(SynConfig.load(context.repoRoot())::get);
        branch = settings.branch();
        treeName = WorktreeSettings.load(main).treeName();
        Path file = (plan == null ? context.repoRoot().resolve(settings.plan()) : plan).toAbsolutePath().normalize();
        PlanFile planFile = PlanFile.read(file);
        CoordPlan parsed = CoordPlan.parse(planFile.content());
        PlanFile.Kb kb = checkedKb(planFile);
        Opened opened = new Opened(planFile, parsed, kb, checkedLedger(context, kb),
                today == null ? LocalDate.now(ZoneOffset.UTC) : today, mutate);
        boolean deletedEarlier = reopen && CoordRowClose.find(parsed, rowId).isEmpty()
                && opened.ledgerFile().ledger().last(rowId).isPresent();
        return deletedEarlier ? reopenDeleted(opened) : closeRow(context, main, opened);
    }

    /** The plan, kb clone and ledger one close read and checked, its date, and whether it writes. */
    private record Opened(PlanFile planFile, CoordPlan parsed, PlanFile.@Nullable Kb kb, LedgerFile ledgerFile,
            LocalDate day, boolean mutate) {
    }

    private Report closeRow(Context context, Path main, Opened opened) {
        Path file = opened.planFile().path();
        String content = opened.planFile().content();
        CoordPlan parsed = opened.parsed();
        PlanFile.Kb kb = opened.kb();
        LedgerFile ledgerFile = opened.ledgerFile();
        LocalDate day = opened.day();
        boolean mutate = opened.mutate();
        CoordPlan.Row row = CoordRowClose.row(parsed, rowId);
        CoordPlan.Table table = parsed.table().orElseThrow();
        String shaCell = CoordRowClose.unquote(row.cell(table, "sha").orElse(""));
        Path treeDir = treeOf(row, table, main);
        Landing landing = landing(main, treeDir, shaCell);
        List<String> shas = shas(landing.full(), landing.treeHead(), shaCell);
        CoordRowClose.Outcome outcome = CoordRowClose.close(parsed, new CoordRowClose.Request(rowId, status,
                landing.shortSha(), shas, evidence, day, force));
        LedgerClose.Change change = ledgerChange(ledgerFile.ledger(), EntryRow.of(table, row), landing.shortSha(), day);
        List<String> lint = CoordRowClose.lint(parsed, rowId, shas, "yes".equals(landing.pushed()), landing.full() != null,
                branch);
        Path entryFile = removedEntry(table, row, outcome, file);
        refuseDirtyEntry(kb, entryFile);
        Archived archived = archived(kb, file, outcome);
        String trees = trees(context, main, treeDir, landing.full() != null, mutate);
        List<Path> files = new ArrayList<>(transientFiles(main, content + "\n" + Backlog.textBeside(file)));
        if (entryFile != null) {
            files.add(entryFile);
        }
        if (mutate) {
            append(ledgerFile, change);
            write(opened.planFile(), outcome);
            files.forEach(CoordCloseRow::delete);
            archived.write();
        }
        String kbLine = commitKb(kb, outcome, ledgerToCommit(kb, ledgerFile, change), entryFile, archived.path(),
                landing.shortSha(), mutate);
        String shortSha = landing.shortSha();
        return new Report(rowId, outcome.oldStatus(), outcome.newStatus(), shortSha == null ? "" : shortSha,
                landing.pushed(), mutate, outcome.added(), outcome.removed(), outcome.diff(),
                outcome.ticked().stream().map(Object::toString).toList(), outcome.needsEvidence(), outcome.dependants(), lint,
                landing.mainDirty(), trees, files.stream().map(Path::toString).toList(), kbLine,
                ledgerText(change, mutate) + archived.note(),
                landing.full() == null ? List.of() : unblocked(outcome.content(), ledgerFile.ledger()));
    }

    /** The done archive and the lines it gains; {@code archive} is null when there is nothing to save or nowhere. */
    private record Archived(@Nullable DoneArchive archive, String lines, String note) {

        void write() {
            if (archive != null) {
                archive.write(lines);
            }
        }

        @Nullable Path path() {
            return archive == null ? null : archive.path();
        }
    }

    /**
     * Where the Open items this close removes on evidence are saved, as {@code coord-close-item} saves its own. Refused
     * when the archive is dirty in kb. Without a session identity they are not saved, and the close says so.
     */
    private Archived archived(PlanFile.@Nullable Kb kb, Path plan, CoordRowClose.Outcome outcome) {
        if (outcome.ticked().isEmpty()) {
            return new Archived(null, "", "");
        }
        String session = writes.environmentSession.get();
        if (session == null || session.isBlank()) {
            return new Archived(null, "", "; removed Open items not archived (CLAUDE_CODE_SESSION_ID is unset)");
        }
        Path path = DoneArchive.beside(plan);
        String inKb = kb == null ? null : PlanFile.inKb(kb, path);
        if (kb != null && inKb != null && PlanFile.dirty(kb, inKb, git)) {
            throw new CoordRowClose.Refusal(path + " has uncommitted changes in kb; commit or revert them first");
        }
        LocalDate day = today == null ? LocalDate.now(ZoneOffset.UTC) : today;
        String lines = outcome.ticked().stream()
                .map(item -> "- " + item.item().replaceFirst("^- \\[ \\] ", "").strip() + " | evidence: "
                        + item.evidence().strip() + " (closed " + day + ")")
                .collect(Collectors.joining("\n"));
        return new Archived(DoneArchive.open(path, DoneArchive.session(null, session)), lines, "");
    }

    /** The rows this landing unblocks; the closed row counts as landed even when it has left the plan. */
    private List<String> unblocked(String content, LandedLedger ledger) {
        Set<String> landed = Stream.concat(ledger.landed().stream().map(LandedLedger.Line::entry), Stream.of(rowId))
                .collect(Collectors.toUnmodifiableSet());
        return Unblocked.after(content, rowId, landed);
    }

    /** A {@code --reopen} of a row an earlier close deleted: the ledger marker alone; nothing else changed or removed. */
    private Report reopenDeleted(Opened opened) {
        if (!evidence.isEmpty()) {
            throw new CoordRowClose.Refusal("no row " + rowId + " in the plan to take --evidence for; close an Open item "
                    + "with coord-close-item");
        }
        LedgerFile ledgerFile = opened.ledgerFile();
        LedgerClose.Change change = LedgerClose.reopened(ledgerFile.ledger(), rowId, opened.day());
        if (opened.mutate()) {
            append(ledgerFile, change);
        }
        CoordRowClose.Outcome untouched = new CoordRowClose.Outcome("not in plan", status, opened.planFile().content(),
                "", 0, 0, List.of(), List.of(), List.of());
        String kbLine = commitKb(opened.kb(), untouched, ledgerToCommit(opened.kb(), ledgerFile, change), null, null,
                null, opened.mutate());
        return new Report(rowId, untouched.oldStatus(), untouched.newStatus(), "", "-", opened.mutate(), 0, 0, "",
                List.of(), List.of(), List.of(), List.of(), List.of(), "none", List.of(), kbLine,
                ledgerText(change, opened.mutate()), List.of());
    }

    /** Refuses deleting an entry file whose content kb does not have: uncommitted edits, or never committed. */
    private void refuseDirtyEntry(PlanFile.@Nullable Kb kb, @Nullable Path entryFile) {
        if (kb == null || entryFile == null) {
            return;
        }
        String inKb = PlanFile.inKb(kb, entryFile);
        if (inKb != null && PlanFile.dirty(kb, inKb, git)) {
            throw new CoordRowClose.Refusal(entryFile + " has uncommitted changes in kb and closing the row deletes it; "
                    + "commit or revert them first");
        }
    }

    /**
     * The entry file of a pointer row this close deletes (only when the row itself goes), or null: a legacy table, a
     * row that stays, or no such file.
     */
    private static @Nullable Path removedEntry(CoordPlan.Table table, CoordPlan.Row row,
            CoordRowClose.Outcome outcome, Path plan) {
        if (table.column("entry") < 0 || !"deleted".equals(outcome.newStatus())) {
            return null;
        }
        Path entry = EntryFiles.resolve(Objects.requireNonNull(plan.getParent(), "absolute path"),
                row.cell(table, "entry").orElse(""));
        return entry != null && Files.isRegularFile(entry) ? entry : null;
    }

    /** The ledger named by {@code coord.ledger}, refused when it lies in the plan's kb clone with uncommitted changes. */
    private LedgerFile checkedLedger(Context context, PlanFile.@Nullable Kb kb) {
        CoordSettings settings = CoordSettings.of(SynConfig.load(context.repoRoot())::get);
        LedgerFile ledgerFile = LedgerFile.read(LedgerFile.path(context.repoRoot(), settings));
        String inKb = kb == null ? null : PlanFile.inKb(kb, ledgerFile.path());
        if (kb != null && inKb != null && PlanFile.dirty(kb, inKb, git)) {
            throw new CoordRowClose.Refusal(ledgerFile.path() + " has uncommitted changes in kb; commit or revert them first");
        }
        return ledgerFile;
    }

    /** A landed close's ledger line, a {@code --reopen} marker, or nothing for a plain drop. */
    private LedgerClose.Change ledgerChange(LandedLedger ledger, EntryRow row, @Nullable String shortSha, LocalDate day) {
        if (reopen) {
            return LedgerClose.reopened(ledger, rowId, day);
        }
        if (shortSha == null) {
            return new LedgerClose.Change(null, "unchanged (dropped without --reopen)");
        }
        return LedgerClose.landed(ledger, rowId, shortSha, row.serves(), day, escape.reason);
    }

    private static void append(LedgerFile ledgerFile, LedgerClose.Change change) {
        LandedLedger.Line line = change.line();
        if (line != null) {
            ledgerFile.appendIfUnchanged(line);
        }
    }

    /** The ledger's kb-relative path when a line is (or would be) added and it lies in the plan's kb clone. */
    private static @Nullable String ledgerToCommit(PlanFile.@Nullable Kb kb, LedgerFile ledgerFile, LedgerClose.Change change) {
        return kb == null || change.line() == null ? null : PlanFile.inKb(kb, ledgerFile.path());
    }

    private static String ledgerText(LedgerClose.Change change, boolean mutate) {
        LandedLedger.Line line = change.line();
        if (line == null) {
            return change.note();
        }
        String note = change.note().isEmpty() ? "" : " (" + change.note() + ")";
        return (mutate ? "added " : "would add ") + line.render() + note;
    }

    /** The landed commit (null for a dropped row), the tree's HEAD, unrelated main-tree dirt and the pushed verdict. */
    private record Landing(@Nullable String full, @Nullable String treeHead, List<String> mainDirty, String pushed,
            @Nullable String repo) {

        Landing {
            mainDirty = List.copyOf(mainDirty);
        }

        @Override
        public List<String> mainDirty() {
            return List.copyOf(mainDirty);
        }

        @Nullable String shortSha() {
            if (full == null) {
                return null;
            }
            return repo == null ? full.substring(0, Math.min(SHORT, full.length())) : repo + "@" + full;
        }
    }

    private Landing landing(Path main, @Nullable Path treeDir, String shaCell) {
        String treeHead = treeDir == null ? null : head(treeDir);
        if (!RowStatus.LANDED.is(status)) {
            return new Landing(null, treeHead, List.of(), "-", null);
        }
        if (externalRepo != null) {
            return new Landing(sha, treeHead, List.of(), "external (" + externalRepo + ")", externalRepo);
        }
        String full = resolveSha(main, treeHead, shaCell);
        return new Landing(full, treeHead, unrelatedDirt(main, full), pushed(main, full), null);
    }

    /** The plan's kb clone, refused when the plan is dirty there or {@code --commit-kb} has no repo to commit in. */
    private PlanFile.@Nullable Kb checkedKb(PlanFile planFile) {
        PlanFile.Kb kb = planFile.kb(git);
        if (kb != null && PlanFile.dirty(kb, git)) {
            throw new CoordRowClose.Refusal(planFile.path() + " has uncommitted changes in kb; commit or revert them first");
        }
        if (writes.commitKb && kb == null) {
            throw new CoordRowClose.Refusal("--commit-kb, but " + planFile.path() + " is not in a git repo");
        }
        return kb;
    }

    private @Nullable Path treeOf(CoordPlan.Row row, CoordPlan.Table table, Path main) {
        if (tree != null) {
            Path given = tree.toAbsolutePath().normalize();
            if (!Files.isDirectory(given)) {
                throw new CoordRowClose.Refusal("no tree at " + given);
            }
            return given;
        }
        String cell = CoordRowClose.unquote(row.cell(table, "tree").orElse(""));
        if (cell.isEmpty() || "-".equals(cell)) {
            return null;
        }
        try {
            Path candidate = main.resolve(cell).normalize();
            return Files.isDirectory(candidate) ? candidate : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private @Nullable String head(Path dir) {
        var result = git.run(dir, "rev-parse", "HEAD");
        return result.ok() ? result.stdout().strip() : null;
    }

    private boolean onMaster(Path main, String commit) {
        return git.run(main, "merge-base", "--is-ancestor", commit, branch).ok();
    }

    /** The landed commit: {@code --sha}, else the tree HEAD's master commit, else the row's sha cell; refused unless on master. */
    private String resolveSha(Path main, @Nullable String treeHead, String cell) {
        String full;
        if (sha != null) {
            full = verify(main, sha);
        } else if (treeHead != null) {
            full = matchOnMaster(main, treeHead);
        } else if (HEX.matcher(cell).matches()) {
            full = verify(main, cell);
        } else {
            throw new CoordRowClose.Refusal("no sha for " + rowId + ": give --sha, or --tree for its tree");
        }
        if (!onMaster(main, full)) {
            throw new CoordRowClose.Refusal("sha " + full.substring(0, SHORT) + " is not on " + branch);
        }
        return full;
    }

    private String verify(Path main, String given) {
        var result = git.run(main, "rev-parse", "--verify", "-q", given + "^{commit}");
        if (!result.ok()) {
            throw new CoordRowClose.Refusal("no commit " + given + " in " + main);
        }
        return result.stdout().strip();
    }

    /**
     * The master commit the tree's HEAD became: HEAD itself when it is on master, else the one commit on master (and not
     * in HEAD) with the same subject and patch-id; a worker's commit is rebased when it lands, so its sha changes.
     */
    private String matchOnMaster(Path main, String treeHead) {
        if (onMaster(main, treeHead)) {
            return treeHead;
        }
        String subject = git.run(main, "log", "-1", "--format=%s", treeHead).stdout().strip();
        String patchId = patchId(main, treeHead);
        List<String> matches = new ArrayList<>();
        for (String line : git.run(main, "log", "--format=%H%x09%s", branch, "--not", treeHead).lines()) {
            int tab = line.indexOf('\t');
            if (tab > 0 && line.substring(tab + 1).equals(subject) && patchId.equals(patchId(main, line.substring(0, tab)))) {
                matches.add(line.substring(0, tab));
            }
        }
        if (matches.size() != 1) {
            throw new CoordRowClose.Refusal(matches.size() + " commits on " + branch + " match tree HEAD " + treeHead.substring(0, SHORT)
                    + " ('" + subject + "') by subject and patch-id" + (matches.isEmpty() ? "" : ": " + matches)
                    + "; give --sha");
        }
        return matches.getFirst();
    }

    private String patchId(Path main, String commit) {
        String patch = git.run(main, "show", commit).stdout();
        String line = git.run(main, patch, List.of("patch-id", "--stable")).stdout().strip();
        int space = line.indexOf(' ');
        return space < 0 ? line : line.substring(0, space);
    }

    /** The main tree's dirty files; refused when one of them is a file the landed commit touched (as worktree-land). */
    private List<String> unrelatedDirt(Path main, String full) {
        Set<String> touched = Set.copyOf(git.run(main, "diff-tree", "--root", "--no-commit-id", "--name-only", "-r", full).lines());
        List<String> dirty = git.run(main, "status", "--porcelain").lines().stream().filter(line -> line.length() > 3).toList();
        List<String> overlap = dirty.stream().filter(line -> {
            String path = line.substring(3);
            int arrow = path.indexOf(" -> ");
            return touched.contains(arrow < 0 ? path : path.substring(arrow + 4));
        }).toList();
        if (!overlap.isEmpty()) {
            throw new CoordRowClose.Refusal("the main tree has uncommitted changes in files " + full.substring(0, SHORT)
                    + " touched: " + String.join(", ", overlap));
        }
        return dirty;
    }

    private String pushed(Path main, String full) {
        GitPlanEnvironment environment = new GitPlanEnvironment(main, main, branch);
        if (!environment.hasOrigin()) {
            return "unknown (no origin/<branch> ref)";
        }
        return environment.onOrigin(full) ? "yes" : "no";
    }

    private static List<String> shas(@Nullable String full, @Nullable String treeHead, String cell) {
        List<String> shas = new ArrayList<>();
        for (String candidate : Arrays.asList(full, treeHead, cell)) {
            if (candidate != null && HEX.matcher(candidate).matches()) {
                shas.add(candidate);
            }
        }
        return shas;
    }

    /** The worktree-sweep rule for the row's one tree: removed only when landed, clean, idle and old enough. */
    private String trees(Context context, Path main, @Nullable Path treeDir, boolean landed, boolean mutate) {
        if (treeDir == null) {
            return "none";
        }
        if (!landed) {
            return "kept(dropped: discarding work is the owner's call) " + treeDir + "; run: syn worktree-remove " + treeDir;
        }
        Path sandbox = Worktrees.sandboxOf(treeDir, Worktrees.root(main));
        if (sandbox == null || !sandbox.resolve(treeName).equals(treeDir)) {
            return "kept(not a tree under the worktree root) " + treeDir;
        }
        List<String> reasons = keepReasons(main, sandbox, treeDir);
        if (!reasons.isEmpty()) {
            return "kept(" + String.join(" ", reasons) + ") " + treeDir;
        }
        if (!mutate) {
            return "would remove " + sandbox;
        }
        TreeRemoval.removeTree(context, main, sandbox, treeName);
        return "removed " + sandbox;
    }

    /** Why worktree-sweep would keep the tree: UNLANDED, DIRTY(n), YOUNG, IN-USE, NOT-OWNED; empty when it may go. */
    private List<String> keepReasons(Path main, Path sandbox, Path treeDir) {
        List<String> reasons = new ArrayList<>();
        String treeHead = head(treeDir);
        if (treeHead == null || !onMaster(main, treeHead) || !TreeRemoval.libraryProblems(main, sandbox).isEmpty()) {
            reasons.add("UNLANDED");
        }
        int dirty = git.run(treeDir, "status", "--porcelain").lines().size();
        if (dirty > 0) {
            reasons.add("DIRTY(" + dirty + ")");
        }
        if (TreeSweep.isYoung(sandbox, TreeSweep.minAge(main))) {
            reasons.add("YOUNG");
        }
        if (Worktrees.hasOpenSession(treeDir)) {
            reasons.add("IN-USE");
        }
        if (Worktrees.notOwnedReason(main, sandbox, treeName) != null) {
            reasons.add("NOT-OWNED");
        }
        return reasons;
    }

    /**
     * Deploy logs older than 14 days that neither the plan nor its backlog cites ({@code planContent} is both), and
     * test-session cookie jars; nothing else.
     */
    private static List<Path> transientFiles(Path main, String planContent) {
        long cutoff = System.currentTimeMillis() - LOG_AGE_DAYS * 24 * 60 * 60 * 1000;
        List<Path> found = new ArrayList<>();
        for (Path log : list(main.resolve(".syn-cache/deploy-logs"), ".log")) {
            String name = String.valueOf(log.getFileName());
            String stem = name.substring(0, name.length() - ".log".length());
            if (modified(log) < cutoff && !planContent.contains(stem)) {
                found.add(log);
            }
        }
        found.addAll(list(main.resolve(".syn-cache/test-sessions"), ".cookies"));
        return found;
    }

    private static List<Path> list(Path dir, String suffix) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var children = Files.list(dir)) {
            return children.filter(Files::isRegularFile).filter(file -> file.toString().endsWith(suffix)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long modified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(PlanFile planFile, CoordRowClose.Outcome outcome) {
        if (outcome.added() + outcome.removed() != 0) {
            planFile.overwrite(outcome.content());
        }
    }

    /** Commits the plan path alone ({@code git commit -- <path>} leaves anything else staged out); never pushes. */
    private String commitKb(PlanFile.@Nullable Kb kb, CoordRowClose.Outcome outcome, @Nullable String ledger,
            @Nullable Path entryFile, @Nullable Path archive, @Nullable String shortSha, boolean mutate) {
        if (!writes.commitKb || kb == null) {
            return "not requested";
        }
        String message = "coordinator-plan: close " + rowId + " (" + (shortSha == null ? status : shortSha) + ")";
        List<String> paths = commitPaths(kb, ledger, entryFile, archive);
        if (!mutate) {
            return "would commit " + String.join(" ", paths) + " '" + message + "' (with --apply)";
        }
        if (outcome.added() + outcome.removed() == 0 && ledger == null) {
            return "nothing to commit (plan and ledger unchanged)";
        }
        return PlanFile.commit(kb, paths, message, git);
    }

    /** The plan, plus the ledger, the deleted entry file and the done archive when there are any (kb-relative). */
    private static List<String> commitPaths(PlanFile.Kb kb, @Nullable String ledger, @Nullable Path entryFile,
            @Nullable Path archive) {
        List<String> paths = new ArrayList<>(List.of(kb.plan()));
        if (ledger != null) {
            paths.add(ledger);
        }
        String entryPath = entryFile == null ? null : PlanFile.inKb(kb, entryFile);
        if (entryPath != null) {
            paths.add(entryPath);
        }
        String archivePath = archive == null ? null : PlanFile.inKb(kb, archive);
        if (archivePath != null) {
            paths.add(archivePath);
        }
        return paths;
    }

    private static String human(Report report) {
        List<String> lines = new ArrayList<>();
        lines.add("row: " + report.row() + " " + report.oldStatus() + " -> " + report.newStatus());
        lines.add("sha: " + (report.sha().isEmpty() ? "-" : report.sha()) + " pushed: " + report.pushed());
        lines.add("plan: +" + report.added() + " -" + report.removed() + " lines" + (report.applied() ? " (written)" : " (dry run)"));
        if (!report.applied() && !report.diff().isEmpty()) {
            lines.add(report.diff().stripTrailing());
        }
        lines.add("ticked: " + report.ticked().size());
        report.ticked().forEach(item -> lines.add("  " + item));
        lines.add("needs-evidence: " + listOrNone(report.needsEvidence()));
        if (!report.dependants().isEmpty()) {
            lines.add("dependants: " + String.join("; ", report.dependants()));
            lines.add("deleted".equals(report.newStatus()) ? "  row deleted anyway (--force)"
                    : "  row kept, marked " + report.newStatus() + ", because the above still name it: resolve them and "
                            + "run again, or pass --force");
        }
        lines.add("lint: " + listOrNone(report.lint()));
        if (!report.mainDirty().isEmpty()) {
            lines.add("main-dirty (unrelated, left alone): " + String.join(", ", report.mainDirty()));
        }
        lines.add("trees: " + report.trees());
        lines.add("files: " + (report.applied() ? "deleted " : "would delete ") + report.files().size());
        report.files().forEach(path -> lines.add("  " + path));
        lines.add("kb: " + report.kb());
        lines.add("ledger: " + report.ledger());
        report.unblocked().forEach(id -> lines.add("unblocked: " + id));
        return lines.stream().collect(Collectors.joining("\n"));
    }

    private static String listOrNone(List<String> items) {
        return items.isEmpty() ? "none" : String.join("; ", items);
    }
}
