package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.worktree.TreeEnvironment;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * Prints the shell exports that point a shell at a parallel-work tree: {@code SYN_WORKTREE_ROOT} (the tree's sandbox, with
 * its own {@code m2/}), plus the port offset and compose project from {@code .syn-session} for tests that must not
 * collide. {@code worktree.env.root-variable} names a second variable that gets the sandbox too. Use as
 * {@code eval "$(syn worktree-env <path>)"}.
 */
@Command(name = "worktree-env", mixinStandardHelpOptions = true,
        description = "print the sandbox root, port offset and compose project of a parallel-work tree — use when building or testing in one",
        footer = "Example: eval \"$(syn worktree-env /path/to/wt/smoke/<tree>)\"")
public final class WorktreeEnv implements SynCommand {

    @Parameters(arity = "1", paramLabel = "PATH", description = "The tree, its sandbox, or any path inside the tree")
    @Nullable Path path;

    @Override
    public Tier tier() {
        return Tier.READ_ONLY;
    }

    @Override
    public List<String> keywords() {
        return List.of("worktree", "environment", "port offset", "compose project", "parallel work", "sandbox");
    }

    @Override
    public int run(Context context) {
        return TreeEnvironment.print(context, path);
    }
}
