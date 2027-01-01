package com.loudsight.syn.core.worktree;

import static com.loudsight.syn.core.worktree.WorktreeFixture.commitFile;
import static com.loudsight.syn.core.worktree.WorktreeFixture.git;
import static com.loudsight.syn.core.worktree.WorktreeFixture.identity;
import static com.loudsight.syn.core.worktree.WorktreeFixture.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.GenericHostSync;
import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.worktree.WorktreeFixture.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The repos layout: an app {@code repos/widget} with the libraries {@code alpha} and {@code beta} pinned beside it. */
class ReposLayoutTreeTest {

    private static final String PASS = "[INFO] BUILD SUCCESS Tests run: 1, Failures: 0, Errors: 0, Skipped: 0";
    private static final String MANIFEST = ".syn/repos.tsv";

    @TempDir
    Path temp;

    private Path workspace;
    private Path main;
    private Path alpha;
    private Path beta;

    @BeforeEach
    void layOutTheWorkspace() throws IOException {
        workspace = Files.createDirectories(temp.toRealPath().resolve("code"));
        alpha = library("alpha");
        beta = library("beta");
        main = Files.createDirectories(workspace.resolve("repos/widget"));
        Files.createDirectories(main.resolve(".syn"));
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.branch=main\nworktree.layout=repos\nworktree.archive="
                + workspace.resolve("archive") + "\nworktree.sweep.transcripts=" + workspace.resolve("projects")
                + "\nworktree.sweep.idle-hours=0\n");
        Files.writeString(main.resolve(MANIFEST), "# pins\n" + row("alpha", alpha) + row("beta", beta));
        Files.createSymbolicLink(main.resolve("kb"), Path.of("../../kb"));
        Files.createDirectories(workspace.resolve("kb"));
        git(main, "init", "-q", "-b", "main");
        identity(main);
        git(main, "add", ".");
        git(main, "commit", "-q", "-m", "widget");
    }

    private Path library(String name) throws IOException {
        Path repo = Files.createDirectories(workspace.resolve("repos").resolve(name));
        git(repo, "init", "-q", "-b", "main");
        identity(repo);
        commitFile(repo, name + ".txt", name);
        return repo;
    }

    private static String row(String name, Path repo) {
        return name + "\tgit@example.com:x/" + name + ".git\t" + git(repo, "rev-parse", "HEAD") + "\n";
    }

    private Path create(String name, String... libraries) {
        Result created = run(main, context -> TreeCreation.create(context, name, null, List.of(libraries)));
        assertEquals(0, created.exit(), created.stderr());
        return workspace.resolve("wt").resolve(name).resolve("repos/widget");
    }

    private Result land(Path tree) {
        return run(main, context -> TreeLanding.land(context, tree, new TreeLanding.Claim(PASS, null)));
    }

    private String pin(Path repo, String name) {
        return Objects.requireNonNull(RepoManifest.at(repo, "main", MANIFEST).get(name));
    }

    @Test
    void createPutsAWorktreeOfEachLibraryBesideTheApplicationAtItsPin() throws IOException {
        String pinned = git(alpha, "rev-parse", "HEAD");
        commitFile(alpha, "later.txt", "not pinned");

        Path tree = create("one");

        Path library = tree.resolveSibling("alpha");
        assertEquals(pinned, git(library, "rev-parse", "HEAD"));
        assertTrue(Files.exists(tree.resolveSibling("beta").resolve("beta.txt")));
        assertTrue(Files.isDirectory(tree.resolve("kb")), "the committed kb link reaches the sandbox");
        String maven = workspace.resolve("wt/one/m2/repository").toString();
        assertTrue(Files.readString(library.resolve(".mvn/maven.config")).contains(maven));
        assertEquals("", git(tree, "status", "--porcelain"));
        assertEquals("", git(library, "status", "--porcelain"));
    }

    @Test
    void aHookGetsTheSandboxWithTheRootLinksPointingIntoItsOwnTree() throws IOException {
        commitFile(main, "widget.txt", "widget");
        Files.createSymbolicLink(workspace.resolve("widget.txt"), Path.of("repos/widget/widget.txt"));
        Files.createSymbolicLink(workspace.resolve("elsewhere"), Path.of("repos/alpha"));
        Path sandbox = workspace.resolve("wt/hooked");

        Result made = run(main, context -> TreeCreation.createForHook(context, "hooked", null, List.of()));

        assertEquals(0, made.exit(), made.stderr());
        assertEquals(sandbox.toString(), made.stdout().strip());
        assertEquals(Path.of("repos/widget/widget.txt"), Files.readSymbolicLink(sandbox.resolve("widget.txt")));
        assertEquals(sandbox.resolve("repos/widget/widget.txt").toRealPath(), sandbox.resolve("widget.txt").toRealPath());
        assertFalse(Files.exists(sandbox.resolve("elsewhere"), LinkOption.NOFOLLOW_LINKS));

        Result removed = run(main, context -> TreeRemoval.remove(context, sandbox, false));

        assertEquals(0, removed.exit(), removed.stderr());
        assertFalse(Files.exists(sandbox));
        assertTrue(Files.exists(main.resolve("widget.txt")));
    }

    @Test
    void theSandboxReachesTheSharedKbWhenTheApplicationDoesNotCommitTheLink() throws IOException {
        git(main, "rm", "-q", "--cached", "kb");
        git(main, "commit", "-q", "-m", "kb link untracked");

        Path tree = create("untracked");

        Path sandbox = workspace.resolve("wt/untracked");
        assertEquals(workspace.resolve("kb"), sandbox.resolve("kb").toRealPath());
        assertEquals(workspace.resolve("kb"), tree.resolve("kb").toRealPath());
    }

    @Test
    void createTakesOnlyTheNamedLibrariesAndRefusesUnknownOnes() {
        Path tree = create("some", "beta");

        assertFalse(Files.exists(tree.resolveSibling("alpha")));
        assertTrue(Files.exists(tree.resolveSibling("beta")));
        Result refused = run(main, context -> TreeCreation.create(context, "none", null, List.of("gamma")));
        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("gamma"), refused.stderr());
        assertFalse(Files.exists(workspace.resolve("wt/none")));
    }

    @Test
    void landRebasesTheLibraryMovesItFirstAndBumpsItsPin() throws IOException {
        Path tree = create("land");
        Path library = tree.resolveSibling("alpha");
        String betaPin = pin(main, "beta");
        commitFile(library, "change.txt", "from the tree");
        commitFile(tree, "app.txt", "app change");
        commitFile(alpha, "meanwhile.txt", "from main");

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        String tip = git(alpha, "rev-parse", "main");
        assertEquals(tip, pin(main, "alpha"));
        assertEquals(betaPin, pin(main, "beta"));
        assertTrue(Files.exists(alpha.resolve("change.txt")) && Files.exists(alpha.resolve("meanwhile.txt")));
        assertTrue(Files.exists(main.resolve("app.txt")));
        assertTrue(Files.readString(main.resolve(MANIFEST)).startsWith("# pins\n"));
    }

    @Test
    void landMovesThePinToACommitAlreadyOnTheLibraryBranch() throws IOException {
        Path tree = create("bumpOnly");
        commitFile(alpha, "merged.txt", "merged elsewhere");
        git(tree.resolveSibling("alpha"), "checkout", "-q", "--detach", "main");

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertEquals(git(alpha, "rev-parse", "main"), pin(main, "alpha"));
    }

    @Test
    void landRefusesAConflictingLibraryAndChangesNothing() throws IOException {
        Path tree = create("clash");
        commitFile(tree.resolveSibling("alpha"), "alpha.txt", "tree");
        commitFile(alpha, "alpha.txt", "main");
        String appHead = git(main, "rev-parse", "main");
        String libraryHead = git(alpha, "rev-parse", "main");

        Result refused = land(tree);

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("alpha"), refused.stderr());
        assertEquals(appHead, git(main, "rev-parse", "main"));
        assertEquals(libraryHead, git(alpha, "rev-parse", "main"));
    }

    /** The tree's manifest renames alpha's row to gamma; alpha's checkout stays under the old name. */
    private void renameAlphaRow(Path tree) throws IOException {
        Path manifest = tree.resolve(MANIFEST);
        Files.writeString(manifest, Files.readString(manifest).replace("alpha\t", "gamma\t"));
        git(tree, "commit", "-q", "-am", "rename alpha to gamma");
    }

    @Test
    void landTakesARenameWhoseOldLibraryCommitsAreAlreadyOnItsBranch() throws IOException {
        Path tree = create("renamedMerged");
        commitFile(alpha, "merged.txt", "merged elsewhere");
        git(tree.resolveSibling("alpha"), "checkout", "-q", "--detach", "main");
        renameAlphaRow(tree);

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertTrue(Files.readString(main.resolve(MANIFEST)).contains("gamma\t"));
    }

    @Test
    void landRefusesADirtyLibraryCheckout() throws IOException {
        Path tree = create("dirty");
        Files.writeString(tree.resolveSibling("beta").resolve("beta.txt"), "edited");

        Result refused = land(tree);

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("../beta/beta.txt"), refused.stderr());
    }

    @Test
    void removeRefusesUnlandedLibraryCommitsAndForceUnregistersTheWorktrees() throws IOException {
        Path tree = create("keep");
        commitFile(tree.resolveSibling("alpha"), "only-here.txt", "work");

        Result refused = run(main, context -> TreeRemoval.remove(context, tree, false));
        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("alpha HEAD"), refused.stderr());

        Result forced = run(main, context -> TreeRemoval.remove(context, tree, true));
        assertEquals(0, forced.exit(), forced.stderr());
        assertFalse(Files.exists(workspace.resolve("wt/keep")));
        assertEquals(1, git(alpha, "worktree", "list").lines().count());
        assertEquals(1, git(beta, "worktree", "list").lines().count());
    }

    @Test
    void sweepArchivesLibraryWorkBeforeRemovingTheTree() throws IOException {
        Path tree = create("swept");
        commitFile(tree.resolveSibling("alpha"), "only-here.txt", "work");
        Files.writeString(tree.resolveSibling("beta").resolve("untracked.txt"), "new");

        Result swept = run(main, context -> TreeSweep.sweep(context, true));

        assertTrue(swept.stdout().contains("UNLANDED DIRTY(1)"), swept.stdout());
        assertFalse(Files.exists(workspace.resolve("wt/swept")), swept.stdout());
        try (var archives = Files.walk(workspace.resolve("archive"))) {
            List<String> names = archives.map(file -> String.valueOf(file.getFileName())).toList();
            assertTrue(names.contains("alpha.bundle") && names.contains("beta.bundle"), names.toString());
        }
    }

    /** Rewrites the tree's manifest and commits it, as the change that renames, adds or removes a library does. */
    private static void commitManifest(Path tree, String from, String to) throws IOException {
        String text = Files.readString(tree.resolve(MANIFEST)).replaceAll("(?m)^" + from + "\n", to);
        commitFile(tree, MANIFEST, text);
    }

    @Test
    void landCarriesARenamedLibrarysCommitsToItsNewRow() throws IOException {
        Path tree = create("rename");
        Path library = tree.resolveSibling("alpha");
        commitFile(library, "change.txt", "renamed inside");
        commitManifest(tree, "alpha\t.*", row("gamma", library));

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertEquals(git(alpha, "rev-parse", "main"), pin(main, "gamma"));
        assertTrue(Files.exists(alpha.resolve("change.txt")));
        assertFalse(RepoManifest.at(main, "main", MANIFEST).containsKey("alpha"));
        assertTrue(landed.stdout().contains("gamma"), landed.stdout());
    }

    @Test
    void landLeavesARenamedLibraryToTheCheckoutOfItsNewNameThatHasItsCommits() throws IOException {
        Path tree = create("moved");
        Path library = tree.resolveSibling("alpha");
        commitFile(library, "change.txt", "before the rename");
        git(workspace.resolve("repos"), "clone", "-q", alpha.toString(), "gamma");
        Path gamma = workspace.resolve("repos/gamma");
        identity(gamma);
        git(gamma, "pull", "-q", "--ff-only", library.toString(), "HEAD");
        git(gamma, "worktree", "add", "-q", "--detach", tree.resolveSibling("gamma").toString());
        commitManifest(tree, "alpha\t.*", row("gamma", gamma));

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertEquals(git(gamma, "rev-parse", "main"), pin(main, "gamma"));
        assertEquals(List.of(), TreeRemoval.libraryProblems(main, workspace.resolve("wt/moved")),
                "the old checkout's commits are on the new name's branch");

        commitFile(library, "after.txt", "after the landing, nowhere else");

        assertTrue(TreeRemoval.libraryProblems(main, workspace.resolve("wt/moved")).toString().contains("alpha HEAD"));
    }

    @Test
    void landSaysWhyWhenALibraryWithCommitsHasNoRowAnyMore() throws IOException {
        Path tree = create("removed");
        commitFile(tree.resolveSibling("alpha"), "change.txt", "work");
        commitManifest(tree, "alpha\t.*", "");
        String appHead = git(main, "rev-parse", "main");

        Result refused = land(tree);

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("alpha") && refused.stderr().contains("no row"), refused.stderr());
        assertEquals(appHead, git(main, "rev-parse", "main"));
    }

    @Test
    void landTakesARemovedRowWhoseLibraryCommitsAreAlreadyOnItsBranch() throws IOException {
        Path tree = create("removedMerged");
        commitFile(alpha, "merged.txt", "merged elsewhere");
        git(tree.resolveSibling("alpha"), "checkout", "-q", "--detach", "main");
        commitManifest(tree, "alpha\t.*", "");

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertFalse(RepoManifest.at(main, "main", MANIFEST).containsKey("alpha"));
    }

    @Test
    void landLandsALibraryTheTreeAdds() throws IOException {
        Path gamma = library("gamma");
        Path tree = create("added");
        Path checkout = tree.resolveSibling("gamma");
        git(gamma, "worktree", "add", "-q", "--detach", checkout.toString());
        String added = row("gamma", gamma);
        commitFile(checkout, "change.txt", "work");
        commitFile(tree, MANIFEST, Files.readString(tree.resolve(MANIFEST)) + added);

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertEquals(git(gamma, "rev-parse", "main"), pin(main, "gamma"));
        assertTrue(Files.exists(gamma.resolve("change.txt")));
    }

    @Test
    void landMovesTheOtherLibraryCheckoutsToThePinsItLandsOn() throws IOException {
        Path tree = create("others");
        commitFile(beta, "newer.txt", "landed by another tree");
        commitFile(main, MANIFEST, "# pins\n" + row("alpha", alpha) + row("beta", beta));
        commitFile(tree.resolveSibling("alpha"), "change.txt", "work");

        Result landed = land(tree);

        assertEquals(0, landed.exit(), landed.stderr());
        assertEquals(pin(main, "beta"), git(tree.resolveSibling("beta"), "rev-parse", "HEAD"));
    }

    @Test
    void theOtherLayoutLeavesAReposTreeAlone() throws IOException {
        Path tree = create("switched");
        Path config = main.resolve(".syn/config.properties");
        Files.writeString(config, Files.readString(config).replace("worktree.layout=repos", "worktree.layout=superproject")
                + "worktree.root=" + workspace.resolve("wt") + "\n");

        Result refused = run(main, context -> TreeRemoval.remove(context, workspace.resolve("wt/switched"), true));

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("other layout"), refused.stderr());
        assertTrue(Files.exists(tree));
    }

    @Test
    void theBuiltInHostSyncChecksOutThePinsOfThePulledManifest() throws IOException {
        Path host = Files.createDirectories(temp.toRealPath().resolve("host/repos"));
        for (String name : List.of("widget", "alpha", "beta")) {
            git(host, "clone", "-q", workspace.resolve("repos").resolve(name).toString(), name);
        }
        commitFile(alpha, "new.txt", "newer");
        Files.writeString(main.resolve(MANIFEST), "# pins\n" + row("alpha", alpha) + row("beta", beta));
        git(main, "commit", "-q", "-am", "bump alpha");

        String fragment = GenericHostSync.of(SynConfig.load(main)).syncFragment();
        Cmd.Result synced = Cmd.of("bash", "-c", "set -e\n" + fragment).dir(host.resolve("widget")).mergeErr().capture();

        assertTrue(synced.ok(), synced.stdout());
        assertEquals(git(alpha, "rev-parse", "HEAD"), git(host.resolve("alpha"), "rev-parse", "HEAD"));
        assertEquals(git(beta, "rev-parse", "HEAD"), git(host.resolve("beta"), "rev-parse", "HEAD"));
    }
}
