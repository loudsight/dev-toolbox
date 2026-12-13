package com.loudsight.syn.core.worktree;

import com.loudsight.syn.core.SynConfig;

/**
 * How the repositories of a workspace sit beside each other ({@code worktree.layout}).
 *
 * <p>{@link #SUPERPROJECT} (the default): the libraries are submodules of the main tree, a tree is
 * {@code <sandbox>/<repo>}. {@link #REPOS}: the main tree and its libraries are sibling clones in one {@code repos/}
 * directory, pinned by a manifest in the main tree ({@link RepoManifest}); a tree is {@code <sandbox>/repos/<repo>}, with
 * one git worktree per repository beside each other, so relative paths between them hold as they do in the workspace.
 */
public enum WorktreeLayout {
    SUPERPROJECT, REPOS;

    public static final String KEY = "worktree.layout";
    public static final String MANIFEST_KEY = "worktree.manifest";
    public static final String DEFAULT_MANIFEST = ".syn/repos.tsv";

    /** The directory of the {@link #REPOS} layout that holds the repositories, in the workspace and in a sandbox. */
    static final String REPOS_DIR = "repos";

    /** The layout the settings name; throws for any other value, so that a typo never silently means the default. */
    public static WorktreeLayout of(SynConfig config) {
        String value = config.get(KEY).orElse("superproject");
        return switch (value) {
            case "superproject" -> SUPERPROJECT;
            case "repos" -> REPOS;
            default -> throw new IllegalArgumentException(KEY + " must be superproject or repos, not " + value);
        };
    }

    /** The manifest's path relative to the main tree ({@value #MANIFEST_KEY}, default {@value #DEFAULT_MANIFEST}). */
    public static String manifest(SynConfig config) {
        return config.get(MANIFEST_KEY).orElse(DEFAULT_MANIFEST);
    }
}
