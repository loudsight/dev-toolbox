package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.CoordRowClose;
import com.loudsight.syn.core.coord.LedgerClose;
import com.loudsight.syn.core.coord.CoordSettings;
import com.loudsight.syn.core.worktree.TreeLanding;
import com.loudsight.syn.core.worktree.Worktrees;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Lands a coordinator row in one call: {@code worktree-land} of the row's tree, then {@code coord-close-row --apply
 * --commit-kb}, which commits the plan, the ledger and a deleted entry file in kb (it never pushes; {@code
 * coord-round-end} pushes). The landing keeps its verify requirement: the command needs {@code --verify-line} (the
 * worker's quoted {@code mvn -o verify} result) or {@code --no-verify-claim REASON}, checked with the same rule before
 * anything runs, and passes it through. A refused landing stops the command before the row is touched. The row's tree is
 * {@code --tree} or the plan row's tree cell. Under {@code --dry-run} the landing reports and the close is only announced (a row cannot be closed before it has landed).
 *
 * <p>Runs on syn-core: Context#repoRoot for paths, Context#out for output; the other commands run in-process
 * ({@link InProcess}).
 */
@Command(name = "coord-land-row", mixinStandardHelpOptions = true,
        description = "land a coordinator row's tree on the main branch, close the row and commit the kb — use when a worker's row "
                + "is verified and ready to land",
        footer = {"Example:", "  syn coord-land-row T-FOO --verify-line \"BUILD SUCCESS Tests run: 443, Failures: 0, Errors: 0\"",
            "  syn coord-land-row T-DOC --no-verify-claim \"docs only\" --evidence 12='read the diff'"})
public final class CoordLandRow implements SynCommand {

    @Parameters(index = "0", paramLabel = "ROW-ID", description = "The task-table id, e.g. T-FOO")
    String rowId = "";

    @Option(names = "--verify-line", paramLabel = "LINE", description = "The worker's quoted `mvn -o verify` result line (passed to worktree-land)")
    @Nullable String verifyLine;

    @Option(names = "--no-verify-claim", paramLabel = "REASON", description = "Land a non-code row without a verify line (passed to worktree-land)")
    @Nullable String noVerifyReason;

    @Option(names = "--tree", paramLabel = "PATH", description = "The row's tree (default: the plan row's tree cell)")
    @Nullable Path tree;

    @Option(names = "--plan", paramLabel = "FILE", description = "The plan (default: the coord.plan setting)")
    @Nullable Path plan;

    @Option(names = "--evidence", paramLabel = "ITEM=TEXT", description = "Passed to coord-close-row: remove the Open item at line ITEM with this evidence (repeatable)")
    List<String> evidence = new ArrayList<>();

    @Option(names = "--serves", paramLabel = "none", description = "Passed to coord-close-row: only 'none', with --reason, "
            + "for a row that names no objective")
    @Nullable String serves;

    @Option(names = "--reason", paramLabel = "TEXT", description = "Passed to coord-close-row with --serves none")
    @Nullable String reason;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("coordinator", "land", "close row", "worktree-land", "verify line", "kb commit", "coordinate");
    }

    @Override
    public int run(Context context) throws Exception {
        String claimProblem = TreeLanding.claimProblem(verifyLine, noVerifyReason);
        if (claimProblem != null) {
            context.out().errorln("coord-land-row: REFUSED, " + claimProblem);
            return ExitCodes.FAILURE;
        }
        Path landTree;
        try {
            landTree = treeOfRow(context);
        } catch (RowProblem e) {
            context.out().errorln("coord-land-row: " + e.getMessage());
            return ExitCodes.USAGE;
        } catch (CoordSettings.Malformed e) {
            context.out().errorln("coord-land-row: malformed setting in .syn/config.properties: " + e.getMessage());
            return ExitCodes.USAGE;
        }
        if (serves == null && untagged(context)) {
            context.out().errorln("coord-land-row: REFUSED, " + rowId + " names no objective in its serves cell (checked "
                    + "before landing). Tag it, or pass --serves none --reason \"<text>\"");
            return ExitCodes.REFUSED;
        }
        context.out().println("== worktree-land " + landTree);
        List<String> land = new ArrayList<>(List.of(landTree.toString()));
        if (verifyLine != null) {
            land.addAll(List.of("--verify-line", verifyLine));
        } else if (noVerifyReason != null) {
            land.addAll(List.of("--no-verify-claim", noVerifyReason));
        }
        int landed = InProcess.run(new WorktreeLand(), context, land.toArray(String[]::new));
        if (landed != ExitCodes.OK) {
            context.out().errorln("coord-land-row: worktree-land exited " + landed + "; row " + rowId + " not closed");
            return landed;
        }
        context.out().println("== coord-close-row " + rowId);
        if (context.dryRun()) {
            context.out().println("would close " + rowId + " (coord-close-row --apply --commit-kb) after the landing");
            return ExitCodes.OK;
        }
        List<String> close = new ArrayList<>(List.of(rowId, "--tree", landTree.toString()));
        if (plan != null) {
            close.addAll(List.of("--plan", plan.toString()));
        }
        evidence.forEach(item -> close.addAll(List.of("--evidence", item)));
        if (serves != null) {
            close.addAll(List.of("--serves", serves));
        }
        if (reason != null) {
            close.addAll(List.of("--reason", reason));
        }
        close.addAll(List.of("--apply", "--commit-kb"));
        return InProcess.run(new CoordCloseRow(), context, close.toArray(String[]::new));
    }

    /** Whether the plan row's serves cell names no objective; false when the plan or row cannot be read (the close says so). */
    private boolean untagged(Context context) {
        try {
            Path file = plan == null ? context.repoRoot().resolve(CoordSettings.of(SynConfig.load(context.repoRoot())::get).plan()) : plan;
            CoordPlan parsed = parsePlan(file);
            Optional<CoordPlan.Row> row = CoordRowClose.find(parsed, rowId);
            Optional<CoordPlan.Table> table = parsed.table();
            return row.isPresent() && table.isPresent()
                    && !LedgerClose.tagged(row.get().cell(table.get(), "serves").orElse(""));
        } catch (RowProblem | CoordSettings.Malformed e) {
            return false;
        }
    }

    /** {@code --tree}, or the plan row's tree cell resolved against the repo root. */
    private Path treeOfRow(Context context) {
        if (tree != null) {
            return tree.toAbsolutePath().normalize();
        }
        String cell = treeCell(context);
        Path candidate;
        try {
            candidate = Worktrees.mainTree(context).resolve(cell).normalize();
        } catch (InvalidPathException e) {
            throw new RowProblem("row " + rowId + " has an unusable tree cell '" + cell + "' (" + e.getMessage() + "); give --tree", e);
        }
        if (!Files.isDirectory(candidate)) {
            throw new RowProblem("row " + rowId + "'s tree " + candidate + " does not exist; give --tree");
        }
        return candidate;
    }

    /** The row's tree cell in the plan; a {@link RowProblem} when the plan, the row or its cell is missing. */
    private String treeCell(Context context) {
        Path file = plan == null ? context.repoRoot().resolve(CoordSettings.of(SynConfig.load(context.repoRoot())::get).plan()) : plan;
        CoordPlan parsed = parsePlan(file);
        Optional<CoordPlan.Row> row = CoordRowClose.find(parsed, rowId);
        Optional<CoordPlan.Table> table = parsed.table();
        if (row.isEmpty() || table.isEmpty()) {
            throw new RowProblem("no row " + rowId + " in " + file);
        }
        String cell = CoordRowClose.unquote(row.get().cell(table.get(), "tree").orElse(""));
        if (cell.isEmpty() || "-".equals(cell)) {
            throw new RowProblem("row " + rowId + " has no tree cell; give --tree");
        }
        return cell;
    }

    private static CoordPlan parsePlan(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new RowProblem("no plan file at " + file + " and no --tree");
        }
        try {
            return CoordPlan.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The row or its tree cannot be resolved; a usage error. */
    private static final class RowProblem extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RowProblem(String message) {
            super(message);
        }

        RowProblem(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
