package com.loudsight.syn.core.worktree;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import java.nio.file.Path;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The shell exports that point a shell at a tree made by worktree-create: {@code SYN_WORKTREE_ROOT} (the tree's sandbox,
 * which holds its own {@code m2/} and links), the port offset and the compose project recorded in {@code .syn-session}
 * for tests that must not collide. {@code worktree.env.root-variable} names a second variable that gets the sandbox too,
 * for a repo whose environment script reads one of its own.
 */
public final class TreeEnvironment {

    public static final String ROOT_VARIABLE = "SYN_WORKTREE_ROOT";
    public static final String EXTRA_ROOT_VARIABLE_KEY = "worktree.env.root-variable";

    private TreeEnvironment() {
    }

    /** Prints the exports for the tree, its sandbox, or any path inside the tree. */
    public static int print(Context context, @Nullable Path path) {
        Path main = Worktrees.mainTree(context);
        Path root = Worktrees.root(main);
        Path sandbox = path == null ? null : Worktrees.sandboxOf(path, root);
        if (sandbox == null || Worktrees.sessionValue(sandbox, "id").isEmpty()) {
            context.out().errorln("worktree-env: " + path + " is not a tree made by worktree-create under " + root);
            return ExitCodes.FAILURE;
        }
        String notOwned = Worktrees.notOwnedReason(main, sandbox, WorktreeSettings.load(main).treeName());
        if (notOwned != null) {
            context.out().errorln("worktree-env: " + sandbox + " left alone: " + notOwned);
            return ExitCodes.FAILURE;
        }
        context.out().println("export " + ROOT_VARIABLE + "='" + sandbox + "'");
        Optional<String> extra = SynConfig.load(main).get(EXTRA_ROOT_VARIABLE_KEY).filter(name -> !name.isBlank());
        extra.ifPresent(name -> context.out().println("export " + name.strip() + "='" + sandbox + "'"));
        context.out().println("export SYN_PORT_OFFSET='" + Worktrees.sessionValue(sandbox, "port-offset").orElse("0") + "'");
        context.out().println("export COMPOSE_PROJECT_NAME='" + Worktrees.sessionValue(sandbox, "compose-project").orElse("") + "'");
        return ExitCodes.OK;
    }
}
