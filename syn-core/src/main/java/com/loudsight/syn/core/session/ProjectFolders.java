package com.loudsight.syn.core.session;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.worktree.WorktreeLayout;
import com.loudsight.syn.core.worktree.Worktrees;
import com.loudsight.syn.spi.Context;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Every Claude Code project folder that holds a repository's sessions. Claude Code files a session under the directory
 * it was started in: the main checkout or a directory in it, in the {@code repos} layout also the workspace (or its
 * {@code repos/}) around the sibling clones, or a parallel-work tree.
 */
public final class ProjectFolders {

    private ProjectFolders() {
    }

    /** The existing folders of the repository of {@code context}, as the real directories they point to, each once, sorted. */
    public static List<Path> of(Context context) {
        Path main = Worktrees.mainTree(context);
        Path projects = Worktrees.parent(SessionWorkflows.defaultTranscripts(main));
        if (!Files.isDirectory(projects)) {
            return List.of();
        }
        Set<String> exact = new HashSet<>();
        exact.add(name(main));
        if (WorktreeLayout.of(SynConfig.load(context.repoRoot())) == WorktreeLayout.REPOS) {
            Path repos = Worktrees.parent(main);
            exact.add(name(repos));
            exact.add(name(Worktrees.parent(repos)));
        }
        String inMain = name(main) + "-";
        String inTrees = name(Worktrees.root(main)) + "-";
        String ofThisRepo = "-" + String.valueOf(main.getFileName()).replaceAll("[^A-Za-z0-9]", "-");
        Set<Path> found = new HashSet<>();
        try (Stream<Path> listed = Files.list(projects)) {
            for (Path folder : listed.filter(Files::isDirectory).toList()) {
                String name = String.valueOf(folder.getFileName());
                if (exact.contains(name) || name.startsWith(inMain) || (name.startsWith(inTrees) && name.contains(ofThisRepo))) {
                    found.add(folder.toRealPath());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return found.stream().sorted().toList();
    }

    private static String name(Path directory) {
        return String.valueOf(SessionWorkflows.defaultTranscripts(directory).getFileName());
    }
}
