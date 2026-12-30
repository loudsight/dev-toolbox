package com.loudsight.syn.core.worktree;

import com.loudsight.scriptkit.Cmd;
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
 */
final class ReposLanding {

    /**
     * What a landing has to do next.
     *
     * @param problem why it cannot go on, or null
     * @param fastForward the libraries whose main clone's branch must move, before the application's
     */
    record Plan(@Nullable String problem, List<LibraryTree> fastForward) {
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
        for (LibraryTree library : libraries) {
            String pin = mainPins.get(library.name());
            if (untouched(library, pin, branch)) {
                continue;
            }
            // The tree renamed or removed the row: there is no pin to move.
            if (pin != null && !treePins.containsKey(library.name())) {
                if (onBranch(library, library.head(), branch)) {
                    continue;
                }
                return new Plan(library.name() + ": the tree's " + manifest + " has no row for it (renamed or removed), so its commits "
                        + "cannot be pinned; put " + library.head() + " on " + branch + " of " + library.main()
                        + " and land again, or restore the row", List.of());
            }
            Rebased rebased = pin == null ? new Rebased(library.name() + " has no row in " + manifest, "") : rebase(library, pin, branch);
            if (rebased.problem() != null) {
                return new Plan(rebased.problem(), List.of());
            }
            String treePin = treePins.get(library.name());
            if (treePin == null || !library.isAncestor(rebased.commit(), treePin)) {
                bumps.put(library.name(), rebased.commit());
            }
            if (!onBranch(library, rebased.commit(), branch)) {
                fastForward.add(library);
            }
        }
        if (!bumps.isEmpty()) {
            bump(tree, manifest, bumps);
        }
        return new Plan(null, fastForward);
    }

    /** Nothing here that the main tree's pin lacks. */
    private static boolean untouched(LibraryTree library, @Nullable String pin, String branch) {
        // A pin the clones have not fetched cannot be compared: a checkout with nothing of its own is left out.
        return library.contains(pin) || (pin != null && !known(library, pin) && onBranch(library, library.head(), branch));
    }

    private static boolean known(LibraryTree library, String commit) {
        return Cmd.of("git", "-C", library.tree().toString(), "cat-file", "-e", commit + "^{commit}").discardErr().capture().ok();
    }

    private static boolean onBranch(LibraryTree library, String commit, String branch) {
        return Cmd.of("git", "-C", library.main().toString(), "merge-base", "--is-ancestor", commit, branch).discardErr().capture().ok();
    }

    private static Rebased rebase(LibraryTree library, String pin, String branch) {
        String tip = Worktrees.git(library.main(), "rev-parse", branch);
        String head = library.head();
        if (!library.isAncestor(head, tip) && !library.isAncestor(tip, head)
                && !Cmd.of("git", "-C", library.tree().toString(), "rebase", tip).mergeErr().capture().ok()) {
            Cmd.of("git", "-C", library.tree().toString(), "rebase", "--abort").capture();
            return new Rebased(library.name() + ": rebasing onto the main clone's " + branch + " conflicts (aborted; resolve it in "
                    + library.tree() + ")", "");
        }
        String commit = library.head();
        if (!library.isAncestor(pin, commit)) {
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
