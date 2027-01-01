package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * A library's git worktree in a tree of the {@link WorktreeLayout#REPOS} layout: {@code <sandbox>/repos/<name>}, whose
 * repository is the clone {@code <name>} beside the main tree. A tree of the superproject layout has none.
 *
 * @param name the library's directory name
 * @param main the library's main clone
 * @param tree the library's checkout in the sandbox
 */
record LibraryTree(String name, Path main, Path tree) {

    /** The library checkouts in {@code sandbox}, whose application checkout is {@code treeName}. */
    static List<LibraryTree> in(Path main, Path sandbox, String treeName) {
        Path relative = Path.of(treeName);
        Path repos = sandbox.resolve(WorktreeLayout.REPOS_DIR);
        if (relative.getNameCount() < 2 || !Files.isDirectory(repos, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        Path app = sandbox.resolve(relative);
        try (Stream<Path> children = Files.list(repos)) {
            return children.filter(child -> !child.equals(app) && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS))
                    .filter(child -> Worktrees.exists(child.resolve(".git")))
                    .sorted()
                    .map(child -> of(main, String.valueOf(child.getFileName()), child))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static LibraryTree of(Path main, String name, Path tree) {
        return new LibraryTree(name, main.resolveSibling(name), tree);
    }

    /** The checkout's commit; empty when git cannot say. */
    String head() {
        return Cmd.of("git", "-C", tree.toString(), "rev-parse", "HEAD").discardErr().capture().stdout().strip();
    }

    /** Whether the checkout's commit is {@code commitish} or one of its ancestors. */
    boolean contains(@Nullable String commitish) {
        return commitish != null && isAncestor(head(), commitish);
    }

    boolean isAncestor(String ancestor, String descendant) {
        return !ancestor.isEmpty()
                && Cmd.of("git", "-C", tree.toString(), "merge-base", "--is-ancestor", ancestor, descendant).discardErr().capture().ok();
    }

    /**
     * Whether nothing committed here would be lost: the commit is on the main clone's {@code branch} or in the pinned one.
     * A library that {@code pins} no longer names may have been renamed, so the {@code branch} of each pinned library's
     * clone counts for it too.
     */
    boolean landed(String branch, Map<String, String> pins) {
        String head = head();
        if (head.isEmpty()) {
            return false;
        }
        String pin = pins.get(name);
        if (onBranch(main, head, branch) || contains(pin)) {
            return true;
        }
        return pin == null && pins.keySet().stream().anyMatch(other -> onBranch(main.resolveSibling(other), head, branch));
    }

    private static boolean onBranch(Path clone, String commit, String branch) {
        return Files.isDirectory(clone)
                && Cmd.of("git", "-C", clone.toString(), "merge-base", "--is-ancestor", commit, branch).discardErr().capture().ok();
    }

    /** {@code git status --porcelain} lines, their paths relative to the application checkout beside this one. */
    List<String> changes() {
        return WorktreeArchive.status(tree).stream()
                .map(line -> line.substring(0, 3) + "../" + name + "/" + line.substring(3).replace("\"", ""))
                .toList();
    }
}
