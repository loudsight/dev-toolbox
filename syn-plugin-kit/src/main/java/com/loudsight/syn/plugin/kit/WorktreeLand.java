package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.worktree.MainTreeBusy;
import com.loudsight.syn.core.worktree.TreeLanding;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Lands a parallel-work tree's commits on the main tree's branch ({@code worktree.branch}), the only way work leaves a
 * tree. The tree is rebased onto the branch; each submodule whose pointer the tree changed is rebased onto the main
 * tree's submodule branch; submodules are fast-forwarded first and the superproject last. Refuses, changing nothing in
 * the main tree, when the tree is dirty, the main tree is not on the branch, or the main tree has uncommitted changes in a
 * file the landing touches, or while the main tree is being built or verified. A rebase that conflicts is aborted and reported. Never pushes.
 *
 * <p>Land gate: the caller must pass the worker's quoted {@code mvn -o verify} result line ({@code --verify-line}), which
 * must say {@code BUILD SUCCESS}, contain no {@code FAILURE}/{@code ERROR} and report no {@code Failures:}/{@code Errors:}
 * count above 0; or, for a change with nothing to verify, {@code --no-verify-claim "<reason>"}. The claim is appended to
 * {@code <worktree.root>/.land-claims.tsv} when the tree lands. The logic is {@link TreeLanding}.
 */
@Command(name = "worktree-land", mixinStandardHelpOptions = true,
        description = "rebase a parallel-work tree onto the main branch and fast-forward the main tree to it — use when a tree's verified work is ready to land",
        footer = {"Example: syn worktree-land /path/to/wt/smoke/<tree> --verify-line \"BUILD SUCCESS Tests run: 443, Failures: 0, Errors: 0\"",
                "         syn worktree-land /path/to/wt/docs/<tree> --no-verify-claim \"docs-only change, no code\"",
                "Requires the worker's quoted `mvn -o verify` result line (--verify-line) or, for a non-code change, --no-verify-claim REASON.",
                "Refused (exit 1, nothing changed) when neither is given, both are, the line lacks BUILD SUCCESS, contains FAILURE or ERROR,"
                        + " or reports Failures/Errors above 0.",
                "Refused too while a Maven build reads the main tree or a plan row is `verifying`. Each land's claim is logged to the worktree root's .land-claims.tsv."})
public final class WorktreeLand implements SynCommand {

    @Parameters(arity = "0..1", paramLabel = "PATH", description = "The tree to land (default: the tree syn runs in)")
    @Nullable Path path;

    @Option(names = "--verify-line", paramLabel = "LINE",
            description = "The exact `mvn -o verify` result line the worker's hand-back quoted (must say BUILD SUCCESS, no failures or errors)")
    @Nullable String verifyLine;

    @Option(names = "--no-verify-claim", paramLabel = "REASON",
            description = "Land without a verify line (a non-code change); the reason is logged")
    @Nullable String noVerifyReason;

    /** The running Maven processes; replaced in tests. */
    private Supplier<List<MainTreeBusy.MavenProcess>> running = MainTreeBusy::running;

    void running(Supplier<List<MainTreeBusy.MavenProcess>> processes) {
        running = processes;
    }

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("worktree", "land", "merge", "rebase", "fast-forward", "parallel work", "coordinator");
    }

    @Override
    public int run(Context context) {
        return TreeLanding.land(context, path, new TreeLanding.Claim(verifyLine, noVerifyReason), running);
    }
}
