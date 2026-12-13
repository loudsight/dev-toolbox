package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.spi.Context;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Removes a tree made by {@link TreeCreation}: stops the docker containers labelled with its compose project, unregisters
 * the git worktree and deletes the whole sandbox (links themselves, never their targets). A sandbox not proven to be this
 * repository's ({@link Worktrees#notOwnedReason}) is never removed.
 */
public final class TreeRemoval {

    private TreeRemoval() {
    }

    /**
     * Removes the tree or sandbox at {@code given}. Refuses, listing why, while the tree has uncommitted changes or commits
     * not on the main tree's branch, unless {@code force}; refuses always for a sandbox not proven to be this repository's.
     */
    public static int remove(Context context, Path given, boolean force) {
        Path main = Worktrees.mainTree(context);
        WorktreeSettings settings = WorktreeSettings.load(main);
        Path root = Worktrees.root(main);
        Path absolute = given.toAbsolutePath().normalize();
        Path sandbox = absolute;
        Path treeName = Path.of(settings.treeName());
        if (absolute.endsWith(treeName)) {
            for (int step = 0; step < treeName.getNameCount(); step++) {
                sandbox = Worktrees.parent(sandbox);
            }
        }
        if (!root.equals(sandbox.getParent())) {
            context.out().errorln("worktree-remove: " + absolute + " is not a tree under " + root);
            return ExitCodes.FAILURE;
        }
        if (refused(context, main, sandbox, settings, force)) {
            return ExitCodes.FAILURE;
        }
        if (context.dryRun()) {
            context.out().println("would remove " + sandbox);
            return ExitCodes.OK;
        }
        removeTree(context, main, sandbox, settings.treeName());
        return ExitCodes.OK;
    }

    /** Says why and returns true when {@code sandbox} must stay: not proven ours, or (without {@code force}) work would be lost. */
    private static boolean refused(Context context, Path main, Path sandbox, WorktreeSettings settings, boolean force) {
        String notOwned = Worktrees.notOwnedReason(main, sandbox, settings.treeName());
        if (notOwned != null) {
            context.out().errorln("worktree-remove: REFUSED, " + sandbox + " left alone: " + notOwned);
            return true;
        }
        Path tree = sandbox.resolve(settings.treeName());
        List<String> problems = force ? List.of() : lost(main, sandbox, settings);
        if (!problems.isEmpty()) {
            context.out().errorln("worktree-remove: REFUSED, " + tree + " has work that would be lost (--force to discard):");
            problems.forEach(problem -> context.out().errorln("  " + problem));
        }
        return !problems.isEmpty();
    }

    /**
     * Stops the tree's containers, unregisters the worktree and deletes the sandbox; the caller has checked no work is
     * lost. Throws for a sandbox not proven to be this repository's.
     */
    public static void removeTree(Context context, Path main, Path sandbox, String treeName) {
        String notOwned = Worktrees.notOwnedReason(main, sandbox, treeName);
        if (notOwned != null) {
            throw new IllegalStateException(sandbox + " left alone: " + notOwned);
        }
        Path tree = sandbox.resolve(treeName);
        stopCompose(sandbox, context);
        try {
            Worktrees.locked(Worktrees.parent(sandbox), () -> {
                removeLibraries(main, sandbox, treeName);
                // Only this tree's record, never a blanket prune: git's records prove who owns other missing checkouts.
                if (Files.exists(tree) || Worktrees.listsWorktree(main, sandbox, treeName)) {
                    Worktrees.git(main, "worktree", "remove", "--force", tree.toString());
                }
                deleteTree(sandbox);
                WorktreeRegistry.drop(Worktrees.parent(sandbox), String.valueOf(sandbox.getFileName()));
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        context.out().println("removed " + sandbox);
    }

    /** {@link #problems} of the tree and of each library checkout beside it. */
    private static List<String> lost(Path main, Path sandbox, WorktreeSettings settings) {
        Path tree = sandbox.resolve(settings.treeName());
        List<String> found = new ArrayList<>(Files.exists(tree) ? problems(main, tree, settings.branch()) : List.of());
        found.addAll(libraryProblems(main, sandbox));
        return found;
    }

    /**
     * Why removing the library checkouts in {@code sandbox} would lose work; always empty in the superproject layout,
     * where {@link #problems} sees the submodules.
     */
    public static List<String> libraryProblems(Path main, Path sandbox) {
        WorktreeSettings settings = WorktreeSettings.load(main);
        List<String> found = new ArrayList<>();
        Map<String, String> pins = RepoManifest.at(main, settings.branch(), settings.manifest());
        for (LibraryTree library : LibraryTree.in(main, sandbox, settings.treeName())) {
            library.changes().forEach(line -> found.add("uncommitted: " + line));
            if (!library.landed(settings.branch(), pins)) {
                found.add(library.name() + " HEAD is not on its main clone's " + settings.branch() + " (unlanded commits)");
            }
        }
        return found;
    }

    private static void removeLibraries(Path main, Path sandbox, String treeName) {
        for (LibraryTree library : LibraryTree.in(main, sandbox, treeName)) {
            Worktrees.git(library.main(), "worktree", "remove", "--force", library.tree().toString());
        }
    }

    /** Why removing {@code tree} would lose work: uncommitted changes, and a HEAD not on the main tree's {@code branch}. */
    public static List<String> problems(Path main, Path tree, String branch) {
        List<String> found = new ArrayList<>();
        Cmd.of("git", "-C", tree.toString(), "status", "--porcelain").capture().lines().forEach(line -> found.add("uncommitted: " + line));
        String head = Worktrees.git(tree, "rev-parse", "HEAD");
        if (Cmd.of("git", "-C", main.toString(), "merge-base", "--is-ancestor", head, branch).capture().exitCode() != 0) {
            found.add("HEAD " + head.substring(0, 8) + " is not on the main tree's " + branch + " (unlanded commits)");
        }
        return found;
    }

    private static void stopCompose(Path sandbox, Context context) {
        String project = Worktrees.sessionValue(sandbox, "compose-project").orElse("");
        if (project.isEmpty()) {
            return;
        }
        try {
            List<String> ids = Cmd.of("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + project).discardErr().capture().lines();
            if (!ids.isEmpty()) {
                List<String> remove = new ArrayList<>(List.of("docker", "rm", "-f"));
                remove.addAll(ids);
                Cmd.of(remove).discardErr().capture();
                context.out().errorln("stopped " + ids.size() + " container(s) of " + project);
            }
        } catch (Cmd.CmdException e) {
            context.out().errorln("worktree-remove: docker not available, containers not checked");
        }
    }

    /** Deletes the sandbox without following links, so a link goes and its target stays. */
    private static void deleteTree(Path sandbox) {
        try {
            Files.walkFileTree(sandbox, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
