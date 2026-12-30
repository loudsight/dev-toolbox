package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.spi.Context;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The library half of {@link TreeLanding} in the {@link WorktreeLayout#REPOS} layout. Everything here happens in the tree:
 * each library with commits the main tree's pin lacks is rebased onto the main clone's branch, and the manifest rows are
 * moved to the resulting commits in one commit of the application tree. The caller then fast-forwards the libraries named
 * in the result before the application, so a pin never names a commit the main clone lacks. A library that must go
 * through a pull request lands the same way locally; the pin is pushable once the commit is on its remote's branch.
 *
 * <p>The tree's manifest may add, rename or remove rows. A library it adds lands like any other. The commits of a library
 * whose row it renamed go to the row under the new name (a new row whose commit is at or after the old pin), or are left to
 * a checkout of the new name that holds them. A removed library with commits of its own is refused: nothing would pin them.
 */
final class ReposLanding {

    /**
     * What a landing has to do next.
     *
     * @param problem why it cannot go on, or null
     * @param fastForward the libraries whose main clone's branch must move, before the application's
     * @param notes what the caller is told once it has landed
     */
    record Plan(@Nullable String problem, List<LibraryTree> fastForward, List<String> notes) {
    }

    /** One library's outcome: the commit the manifest should name, or why there is none. */
    private record Rebased(@Nullable String problem, String commit) {
    }

    private ReposLanding() {
    }

    static Plan prepare(Path main, Path tree, List<LibraryTree> libraries, String branch, String manifest) {
        Map<String, String> mainPins = RepoManifest.at(main, branch, manifest);
        Map<String, String> treePins = RepoManifest.at(tree, "HEAD", manifest);
        Map<String, String> bumps = new LinkedHashMap<>();
        List<LibraryTree> fastForward = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (LibraryTree library : libraries) {
            String pin = mainPins.get(library.name());
            String treePin = treePins.get(library.name());
            boolean added = pin == null && treePin != null;
            boolean gone = pin != null && treePin == null;
            if (added ? settled(library, treePin, branch) : untouched(library, pin, branch) || (gone && carried(library, mainPins, treePins))) {
                continue;
            }
            String row = pin != null && gone ? successor(library, pin, mainPins, treePins) : library.name();
            if (row == null) {
                if (onBranch(library, library.head(), branch)) {
                    continue;
                }
                return refused(library.name() + ": the tree's " + manifest + " has no row for it any more, but " + library.tree()
                        + " has commits the main tree's pin lacks, which nothing would pin; if it was renamed, give the new row a"
                        + " commit of this checkout at or after " + pin);
            }
            Rebased rebased = pin == null && !added ? new Rebased(library.name() + " has no row in " + manifest, "")
                    : rebase(library, pin, branch);
            if (rebased.problem() != null) {
                return refused(rebased.problem());
            }
            String rowPin = treePins.get(row);
            if (rowPin == null || !library.isAncestor(rebased.commit(), rowPin)) {
                bumps.put(row, rebased.commit());
            }
            if (!onBranch(library, rebased.commit(), branch)) {
                fastForward.add(library);
            }
            if (!row.equals(library.name()) && !has(library.main().resolveSibling(row), rebased.commit())) {
                notes.add(library.name() + " is " + row + " in " + manifest + " now and its commits are on " + library.main()
                        + "'s " + branch + ": " + library.main().resolveSibling(row) + " needs " + rebased.commit()
                        + " before the main tree builds");
            }
        }
        if (!bumps.isEmpty()) {
            bump(tree, manifest, bumps);
        }
        return new Plan(null, fastForward, notes);
    }

    private static Plan refused(String problem) {
        return new Plan(problem, List.of(), List.of());
    }

    /**
     * Puts each library checkout that is behind the pin of the tree's HEAD on it: the rebase of the tree brings in pins that
     * others landed, and its application (syn included) does not build against older libraries. A checkout with commits
     * the pin lacks is left where it is.
     */
    static void checkOutPins(Context context, Path tree, List<LibraryTree> libraries, String manifest) {
        Map<String, String> pins = RepoManifest.at(tree, "HEAD", manifest);
        for (LibraryTree library : libraries) {
            String pin = pins.get(library.name());
            if (pin == null || pin.equals(library.head()) || (known(library, pin) && !library.isAncestor(library.head(), pin))) {
                continue;
            }
            Cmd.Result moved = Cmd.of("git", "-C", library.tree().toString(), "checkout", "-q", "--detach", pin).mergeErr().capture();
            if (!moved.ok()) {
                context.out().errorln("worktree-land: " + library.tree() + " is not on its pin " + pin + ": " + moved.stdout().strip());
            }
        }
    }

    /** A library the tree adds, with nothing that its clone's branch or the tree's own pin lacks. */
    private static boolean settled(LibraryTree library, @Nullable String treePin, String branch) {
        return onBranch(library, library.head(), branch) && (library.contains(treePin) || (treePin != null && !known(library, treePin)));
    }

    /** Whether the checkout of a library the tree adds holds this one's commits, so that it lands them. */
    private static boolean carried(LibraryTree library, Map<String, String> mainPins, Map<String, String> treePins) {
        return treePins.keySet().stream().filter(name -> !mainPins.containsKey(name))
                .map(name -> library.tree().resolveSibling(name))
                .filter(checkout -> Worktrees.exists(checkout.resolve(".git")))
                .anyMatch(checkout -> Cmd.of("git", "-C", checkout.toString(), "merge-base", "--is-ancestor", library.head(), "HEAD")
                        .discardErr().capture().ok());
    }

    /** The one added row whose commit is of this checkout, between the old pin and its head: its new name, or null. */
    private static @Nullable String successor(LibraryTree library, String pin, Map<String, String> mainPins,
            Map<String, String> treePins) {
        List<String> names = treePins.entrySet().stream()
                .filter(row -> !mainPins.containsKey(row.getKey())
                        && !Worktrees.exists(library.tree().resolveSibling(row.getKey()).resolve(".git"))
                        && library.isAncestor(pin, row.getValue()) && library.isAncestor(row.getValue(), library.head()))
                .map(Map.Entry::getKey).toList();
        return names.size() == 1 ? names.get(0) : null;
    }

    /** Nothing here that the main tree's pin lacks. */
    private static boolean untouched(LibraryTree library, @Nullable String pin, String branch) {
        // A pin the clones have not fetched cannot be compared: a checkout with nothing of its own is left out.
        return library.contains(pin) || (pin != null && !known(library, pin) && onBranch(library, library.head(), branch));
    }

    private static boolean known(LibraryTree library, String commit) {
        return has(library.tree(), commit);
    }

    private static boolean has(Path repo, String commit) {
        return Files.isDirectory(repo) && Cmd.of("git", "-C", repo.toString(), "cat-file", "-e", commit + "^{commit}").discardErr().capture().ok();
    }

    private static boolean onBranch(LibraryTree library, String commit, String branch) {
        return Cmd.of("git", "-C", library.main().toString(), "merge-base", "--is-ancestor", commit, branch).discardErr().capture().ok();
    }

    private static Rebased rebase(LibraryTree library, @Nullable String pin, String branch) {
        String tip = Worktrees.git(library.main(), "rev-parse", branch);
        String head = library.head();
        if (!library.isAncestor(head, tip) && !library.isAncestor(tip, head)
                && !Cmd.of("git", "-C", library.tree().toString(), "rebase", tip).mergeErr().capture().ok()) {
            Cmd.of("git", "-C", library.tree().toString(), "rebase", "--abort").capture();
            return new Rebased(library.name() + ": rebasing onto the main clone's " + branch + " conflicts (aborted; resolve it in "
                    + library.tree() + ")", "");
        }
        String commit = library.head();
        if (pin != null && !library.isAncestor(pin, commit)) {
            return new Rebased(library.name() + ": the main tree pins " + pin + ", which the tree's commit is not on top of; bring "
                    + library.main() + " up to date first", "");
        }
        return new Rebased(null, commit);
    }

    private static void bump(Path tree, String manifest, Map<String, String> bumps) {
        Path file = tree.resolve(manifest);
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (Map.Entry<String, String> entry : bumps.entrySet()) {
                text = RepoManifest.withPin(text, entry.getKey(), entry.getValue());
            }
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Worktrees.git(tree, "add", manifest);
        Worktrees.git(tree, "commit", "-q", "-m", "Land: bump " + String.join(", ", bumps.keySet()) + " in " + manifest);
    }
}
