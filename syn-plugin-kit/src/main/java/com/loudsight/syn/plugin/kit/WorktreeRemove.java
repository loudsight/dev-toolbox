package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.worktree.TreeRemoval;
import com.loudsight.syn.core.worktree.Worktrees;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Removes a tree made by worktree-create: stops the docker containers labelled with its compose project, unregisters the
 * git worktree and deletes the whole sandbox (tree, {@code m2/}, the sandbox links themselves, never their targets).
 * Refuses, listing why, while the tree has uncommitted changes or commits not on the main tree's branch, unless
 * {@code --force}; refuses always for a sandbox not proven to be this repository's. {@code --from-hook} takes the path
 * from the {@code WorktreeRemove} hook's JSON on stdin. The logic is {@link TreeRemoval}.
 */
@Command(name = "worktree-remove", mixinStandardHelpOptions = true,
        description = "remove a parallel-work tree and its Maven repo, refusing dirty or unlanded work — use when finishing parallel work",
        footer = {"Example: syn worktree-remove /path/to/wt/smoke/<tree>",
                "Hook (.claude/settings.json): \"WorktreeRemove\" runs `syn worktree-remove --from-hook`."})
public final class WorktreeRemove implements SynCommand {

    @Parameters(arity = "0..1", paramLabel = "PATH", description = "The tree (or its sandbox) to remove")
    @Nullable Path path;

    @Option(names = "--force", description = "Remove although the tree is dirty or has unlanded commits")
    boolean force;

    @Option(names = "--from-hook", description = "Read the path from the WorktreeRemove hook's JSON on stdin")
    boolean fromHook;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("worktree", "remove tree", "parallel work", "cleanup", "WorktreeRemove hook", "claude -w");
    }

    @Override
    public int run(Context context) {
        Path given = fromHook ? Path.of(Worktrees.hookField(System.in, "worktree_path")) : path;
        if (given == null) {
            context.out().errorln("error: give the tree's PATH (or --from-hook)");
            return ExitCodes.FAILURE;
        }
        return TreeRemoval.remove(context, given, force);
    }
}
