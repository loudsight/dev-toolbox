package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.worktree.TreeCreation;
import com.loudsight.syn.core.worktree.Worktrees;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Makes an isolated tree for parallel work: a sandbox {@code <worktree.root>/<name>/} (default {@code ../wt} beside the
 * repository) holding a detached git worktree, a tree-local Maven repo ({@code m2/}, wired in through an untracked
 * {@code .mvn/maven.config} that falls back to {@code ~/.m2/repository}) and the links the settings name
 * ({@code worktree.link}, {@code worktree.sandbox-link.<name>}), plus {@code .syn-session}. Prints the tree's path and
 * nothing else on stdout, which is what a Claude Code {@code WorktreeCreate} hook needs; {@code --from-hook} takes the
 * name from the hook's JSON on stdin. With {@code worktree.layout=repos} the tree holds the repository and the libraries of
 * its manifest ({@code --repos} narrows them). The logic is {@link TreeCreation}.
 */
@Command(name = "worktree-create", mixinStandardHelpOptions = true,
        description = "create an isolated worktree with its own Maven repo and session id — use when starting parallel work",
        footer = {"Example: syn worktree-create smoke --base main",
                "Hook (.claude/settings.json): \"WorktreeCreate\" runs `syn worktree-create --from-hook --print-path`."})
public final class WorktreeCreate implements SynCommand {

    @Parameters(arity = "0..1", paramLabel = "NAME", description = "The tree's name (default: read from the hook JSON on stdin)")
    @Nullable String name;

    @Option(names = "--base", description = "The commit-ish the tree starts detached at (default: the worktree.branch setting, master)")
    @Nullable String base;

    @Option(names = "--repos", split = ",", paramLabel = "LIB",
            description = "With worktree.layout=repos, the libraries the tree gets (default: every one in the manifest)")
    List<String> repos = new ArrayList<>();

    @Option(names = "--print-path", description = "Print the tree's path (always the case; accepted for the hook)")
    boolean printPath;

    @Option(names = "--from-hook", description = "Read the name from the WorktreeCreate hook's JSON on stdin")
    boolean fromHook;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public List<String> keywords() {
        return List.of("worktree", "parallel work", "isolated tree", "new tree", "coordinator", "WorktreeCreate hook", "claude -w");
    }

    @Override
    public int run(Context context) {
        String raw = fromHook ? Worktrees.hookField(System.in, "name") : name;
        if (raw == null || raw.isBlank()) {
            context.out().errorln("error: give the tree a NAME (or --from-hook)");
            return ExitCodes.FAILURE;
        }
        return fromHook ? TreeCreation.createForHook(context, raw, base, repos) : TreeCreation.create(context, raw, base, repos);
    }
}
