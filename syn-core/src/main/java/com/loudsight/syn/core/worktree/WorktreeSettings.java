package com.loudsight.syn.core.worktree;

import com.loudsight.syn.core.SynConfig;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A repo's worktree settings, from {@code .syn/config.properties} of its main tree.
 *
 * @param branch the branch work lands on, in the repo and its submodules ({@code worktree.branch}, default {@code master})
 * @param treeName the checkout's path inside a sandbox: the main tree's directory name, under {@code repos/} in the
 *        repos layout
 * @param links tree-relative paths each new tree links to the main tree's real target ({@code worktree.link}, default {@code kb})
 * @param sandboxLinks links made in each sandbox, name to path from the main tree ({@code worktree.sandbox-link.<name>})
 * @param idle how long without activity makes a tree idle ({@code worktree.sweep.idle-hours}, default 6)
 * @param archiveRoot where unlanded work is archived ({@code worktree.archive}, default {@code ~/.syn/worktree-archive})
 * @param transcripts where agent transcripts live ({@code worktree.sweep.transcripts}, default {@code ~/.claude/projects})
 * @param layout how the repositories sit beside each other ({@code worktree.layout}, default superproject)
 * @param manifest the library pins of the repos layout, relative to the main tree ({@code worktree.manifest})
 */
public record WorktreeSettings(String branch, String treeName, List<String> links, Map<String, String> sandboxLinks, Duration idle,
        Path archiveRoot, Path transcripts, WorktreeLayout layout, String manifest) {

    public static final String BRANCH_KEY = "worktree.branch";
    public static final String LINK_KEY = "worktree.link";
    public static final String SANDBOX_LINK_PREFIX = "worktree.sandbox-link.";
    public static final String IDLE_KEY = "worktree.sweep.idle-hours";
    public static final String ARCHIVE_KEY = "worktree.archive";
    public static final String TRANSCRIPTS_KEY = "worktree.sweep.transcripts";

    private static final long DEFAULT_IDLE_HOURS = 6;

    public WorktreeSettings {
        links = List.copyOf(links);
        sandboxLinks = Map.copyOf(sandboxLinks);
    }

    /** The settings of the repo whose main checkout is {@code main}. */
    public static WorktreeSettings load(Path main) {
        SynConfig config = SynConfig.load(main);
        Path home = Path.of(System.getProperty("user.home"));
        List<String> links = config.list(LINK_KEY);
        Path name = Objects.requireNonNull(main.toAbsolutePath().normalize().getFileName(), () -> main + " has no directory name");
        WorktreeLayout layout = WorktreeLayout.of(config);
        String treeName = layout == WorktreeLayout.REPOS ? WorktreeLayout.REPOS_DIR + "/" + name : name.toString();
        return new WorktreeSettings(config.get(BRANCH_KEY).orElse("master"), treeName, links.isEmpty() ? List.of("kb") : links,
                config.withPrefix(SANDBOX_LINK_PREFIX),
                Duration.ofHours(config.get(IDLE_KEY).map(Long::parseLong).orElse(DEFAULT_IDLE_HOURS)),
                config.path(ARCHIVE_KEY).orElse(home.resolve(".syn").resolve("worktree-archive")),
                config.path(TRANSCRIPTS_KEY).orElse(home.resolve(".claude").resolve("projects")), layout, WorktreeLayout.manifest(config));
    }
}
