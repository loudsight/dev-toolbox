package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.worktree.TreeSweep;
import com.loudsight.syn.core.worktree.WorktreeRegistry;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.SynCommand;
import com.loudsight.syn.spi.Tier;
import java.util.List;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Tracks and cleans the parallel-work trees under {@code worktree.root}. Lists each tree with its idle time, registry
 * state, landed/dirty status and the action the rule gives it; {@code --apply} carries the actions out: an active tree is
 * never touched, an idle landed clean tree is removed, and any other idle tree is archived before it is removed, staying
 * put when the archive fails. A sandbox not proven to be this repository's is reported and left alone.
 * {@code --register NAME|PATH} records a tree in the registry (task row, agent, state) without sweeping. The logic is
 * {@link TreeSweep}.
 */
@Command(name = "worktree-sweep", mixinStandardHelpOptions = true,
        description = "track and clean parallel-work trees, archiving unlanded or dirty work before removal — use when a round starts or ends",
        footer = {"Examples:", "  syn worktree-sweep --register agent-a1b2c3 --row T-EXAMPLE   (at dispatch)",
            "  syn worktree-sweep --register agent-a1b2c3 --state abandoned   (superseded work)",
            "  syn worktree-sweep            (dry run: classification only)",
            "  syn worktree-sweep --apply    (round end)"})
public final class WorktreeSweep implements SynCommand {

    @Option(names = "--apply", description = "Remove idle landed clean trees; archive, then remove, idle unlanded or dirty ones")
    boolean apply;

    @Option(names = "--register", paramLabel = "NAME|PATH", description = "Record this tree in the registry instead of sweeping")
    @Nullable String register;

    @Option(names = "--row", paramLabel = "ID", description = "With --register: the task row the tree works on")
    @Nullable String row;

    @Option(names = "--agent", paramLabel = "ID", description = "With --register: the agent id (default: from an agent-<id> name)")
    @Nullable String agent;

    @Option(names = "--state", paramLabel = "STATE", defaultValue = WorktreeRegistry.RUNNING,
            description = "With --register: running, done-unlanded, landed or abandoned (default: ${DEFAULT-VALUE})")
    String state = WorktreeRegistry.RUNNING;

    @Override
    public Tier tier() {
        return Tier.LOCAL_MUTATE;
    }

    @Override
    public Tier tierUnder(boolean dryRun) {
        return dryRun || (!apply && register == null) ? Tier.READ_ONLY : tier();
    }

    @Override
    public List<String> keywords() {
        return List.of("worktree", "sweep", "stale trees", "cleanup", "parallel work", "landed", "registry", "archive", "coordinator");
    }

    @Override
    public int run(Context context) {
        return register != null ? TreeSweep.register(context, register, row, agent, state) : TreeSweep.sweep(context, apply);
    }
}
