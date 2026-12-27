package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.worktree.MainTreeBusy;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.spi.Tier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/** The five worktree commands over a repo named {@code widget} on branch {@code main} with one submodule. */
class WorktreeCommandsTest {

    private static final String PASS = "[INFO] BUILD SUCCESS Tests run: 12, Failures: 0, Errors: 0, Skipped: 0";

    @TempDir
    Path temp;

    private Path main;
    private Path root;

    private static void git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t",
                "-c", "protocol.file.allow=always"));
        command.addAll(List.of(args));
        Cmd.of(command).capture().orThrow();
    }

    @BeforeEach
    void mainTreeWithASubmodule() throws Exception {
        temp = temp.toRealPath();
        Path library = temp.resolve("library");
        Files.createDirectories(library);
        Files.writeString(library.resolve("lib.txt"), "lib");
        git(library, "init", "-q", "-b", "main");
        git(library, "add", "lib.txt");
        git(library, "commit", "-q", "-m", "lib");

        main = temp.resolve("code/widget");
        root = temp.resolve("code/wt");
        Files.createDirectories(main.resolve(".syn"));
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.root=" + root + "\nworktree.branch=main\nworktree.archive="
                + temp.resolve("archive") + "\nworktree.sweep.transcripts=" + temp.resolve("projects") + "\n");
        git(main, "init", "-q", "-b", "main");
        git(main, "submodule", "add", "-q", library.toString(), "lib");
        git(main, "add", ".");
        git(main, "commit", "-q", "-m", "widget");
    }

    private static String rev(Path repo, String ref) {
        return Cmd.of("git", "-C", repo.toString(), "rev-parse", ref).capture().orThrow();
    }

    @Test
    void createsADetachedTreeAtTheConfiguredBranchWithItsOwnRepoSubmoduleAndSession() throws Exception {
        Result result = Fixtures.run(new WorktreeCreate(), main, "smoke");

        Path tree = root.resolve("smoke/widget");
        assertEquals(0, result.exit(), result.stderr());
        assertEquals(tree.toString(), result.stdout().strip());
        assertEquals(rev(main, "main"), rev(tree, "HEAD"));
        assertEquals("lib", Files.readString(tree.resolve("lib/lib.txt")));
        assertEquals(temp.resolve("library").toString(), Cmd.of("git", "-C", tree.resolve("lib").toString(), "remote", "get-url", "origin")
                .capture().orThrow().replace("file://", ""));
        String config = Files.readString(tree.resolve(".mvn/maven.config"));
        assertTrue(config.contains("-Dmaven.repo.local=" + root.resolve("smoke/m2/repository")), config);
        String session = Files.readString(root.resolve("smoke/.syn-session"));
        assertTrue(session.contains("port-offset=100") && session.contains("compose-project=syn-widget-smoke")
                && session.contains("repo=" + main), session);
        assertEquals("", Cmd.of("git", "-C", tree.toString(), "status", "--porcelain").capture().orThrow());

        Fixtures.run(new WorktreeCreate(), main, "second");
        assertTrue(Files.readString(root.resolve("second/.syn-session")).contains("port-offset=200"));
    }

    @Test
    void createTakesAnExplicitBaseAndRefusesNoName() throws Exception {
        commitFile(main, "later.txt", "l");

        Result based = Fixtures.run(new WorktreeCreate(), main, "old", "--base", "HEAD~1");
        Result nameless = Fixtures.run(new WorktreeCreate(), main);

        assertEquals(0, based.exit(), based.stderr());
        assertEquals(rev(main, "HEAD~1"), rev(root.resolve("old/widget"), "HEAD"));
        assertEquals(1, nameless.exit());
        assertTrue(nameless.stderr().contains("give the tree a NAME"), nameless.stderr());
    }

    @Test
    void linksTheStandaloneKbAndRemovingTheTreeLeavesItAlone() throws Exception {
        Path kb = Files.createDirectories(temp.resolve("code/kb"));
        Files.writeString(kb.resolve("note.md"), "n");
        Files.createSymbolicLink(main.resolve("kb"), kb);

        Fixtures.run(new WorktreeCreate(), main, "withkb");
        Path tree = root.resolve("withkb/widget");
        Path link = tree.resolve("kb");

        assertTrue(Files.isSymbolicLink(link));
        assertEquals("n", Files.readString(link.resolve("note.md")));
        assertEquals(0, Fixtures.run(new WorktreeRemove(), main, tree.toString()).exit());
        assertEquals("n", Files.readString(kb.resolve("note.md")));
    }

    @Test
    void removeRefusesDirtyAndUnlandedWorkUnlessForced() throws Exception {
        Fixtures.run(new WorktreeCreate(), main, "work");
        Path tree = root.resolve("work/widget");
        Files.writeString(tree.resolve("new.txt"), "x");

        Result dirty = Fixtures.run(new WorktreeRemove(), main, tree.toString());
        assertEquals(1, dirty.exit());
        assertTrue(dirty.stderr().contains("uncommitted: ?? new.txt"), dirty.stderr());

        git(tree, "add", "new.txt");
        git(tree, "commit", "-q", "-m", "work");
        Result unlanded = Fixtures.run(new WorktreeRemove(), main, root.resolve("work").toString());
        assertEquals(1, unlanded.exit());
        assertTrue(unlanded.stderr().contains("unlanded"), unlanded.stderr());
        assertTrue(Files.exists(tree));

        Result forced = Fixtures.run(new WorktreeRemove(), main, tree.toString(), "--force");
        assertEquals(0, forced.exit(), forced.stderr());
        assertFalse(Files.exists(root.resolve("work")));
    }

    @Test
    void removeDeletesACleanTreeAndLeavesALinkTargetAlone() throws Exception {
        Path programs = Files.createDirectories(temp.resolve("programs-target"));
        Files.writeString(programs.resolve("keep.txt"), "keep");
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.root=" + root + "\nworktree.branch=main\n"
                + "worktree.sandbox-link.programs=" + programs + "\n");
        git(main, "commit", "-q", "-am", "link");
        Fixtures.run(new WorktreeCreate(), main, "clean");
        assertTrue(Files.isSymbolicLink(root.resolve("clean/programs")));

        Result result = Fixtures.run(new WorktreeRemove(), main, root.resolve("clean/widget").toString());

        assertEquals(0, result.exit(), result.stderr());
        assertFalse(Files.exists(root.resolve("clean")));
        assertTrue(Files.exists(programs.resolve("keep.txt")));
        assertEquals("", Cmd.of("git", "-C", main.toString(), "worktree", "list", "--porcelain").capture().lines().stream()
                .filter(line -> line.contains("clean")).findAny().orElse(""));
    }

    @Test
    void removeRefusesAPathOutsideTheRootAndNoPath() throws Exception {
        Result result = Fixtures.run(new WorktreeRemove(), main, main.toString());
        Result none = Fixtures.run(new WorktreeRemove(), main);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("not a tree under"), result.stderr());
        assertEquals(1, none.exit());
        assertTrue(none.stderr().contains("give the tree's PATH"), none.stderr());
    }

    /** A tree with its identity configured where the commands (not the test helper) will commit and rebase. */
    private Path newTree(String name) throws Exception {
        git(main, "config", "user.name", "t");
        git(main, "config", "user.email", "t@t");
        Fixtures.run(new WorktreeCreate(), main, name);
        Path tree = root.resolve(name + "/widget");
        for (Path repo : List.of(tree.resolve("lib"), main.resolve("lib"))) {
            git(repo, "config", "user.name", "t");
            git(repo, "config", "user.email", "t@t");
        }
        return tree;
    }

    private static void commitFile(Path repo, String file, String content) throws Exception {
        Files.writeString(repo.resolve(file), content);
        git(repo, "add", file);
        git(repo, "commit", "-q", "-m", "add " + file);
    }

    @Test
    void landFastForwardsTheBranchAndLeavesUnrelatedDirtyFilesAlone() throws Exception {
        Path tree = newTree("land");
        commitFile(tree, "feature.txt", "f");
        commitFile(main, "other.txt", "o"); // the branch moves on, so the tree must be rebased
        Files.writeString(main.resolve("unrelated.txt"), "dirty");
        Files.writeString(main.resolve("other.txt"), "dirty edit");

        Result result = Fixtures.run(new WorktreeLand(), main, tree.toString(), "--verify-line", PASS);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(rev(tree, "HEAD"), rev(main, "main"));
        assertEquals("f", Files.readString(main.resolve("feature.txt")));
        assertEquals("dirty", Files.readString(main.resolve("unrelated.txt")));
        assertEquals("dirty edit", Files.readString(main.resolve("other.txt")));
    }

    @Test
    void landRefusesWhileMavenBuildsTheMainTreeButNotForAWorkerTreeBuild() throws Exception {
        Path tree = newTree("busy");
        commitFile(tree, "feature.txt", "f");
        String before = rev(main, "main");

        Result refused = Fixtures.run(landWhileBuilding(main), main, tree.toString(), "--verify-line", PASS);

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("Maven is building the main tree"), refused.stderr());
        assertEquals(before, rev(main, "main"));

        Result landed = Fixtures.run(landWhileBuilding(tree), main, tree.toString(), "--verify-line", PASS);

        assertEquals(0, landed.exit(), landed.stderr());
    }

    private static WorktreeLand landWhileBuilding(Path cwd) {
        WorktreeLand land = new WorktreeLand();
        land.running(() -> List.of(new MainTreeBusy.MavenProcess(7,
                List.of("org.codehaus.plexus.classworlds.launcher.Launcher", "verify"), cwd)));
        return land;
    }

    @Test
    void landRefusesWhenTheMainTreeHasUncommittedChangesInATouchedFile() throws Exception {
        Path tree = newTree("clash");
        commitFile(tree, "feature.txt", "f");
        Files.writeString(main.resolve("feature.txt"), "mine");
        String before = rev(main, "main");

        Result result = Fixtures.run(new WorktreeLand(), main, tree.toString(), "--verify-line", PASS);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("?? feature.txt"), result.stderr());
        assertEquals(before, rev(main, "main"));
        assertEquals("mine", Files.readString(main.resolve("feature.txt")));
    }

    @Test
    void landRefusesWithoutAPassingVerifyClaimAndChangesNothing() throws Exception {
        Path tree = newTree("unverified");
        commitFile(tree, "feature.txt", "f");
        String before = rev(main, "main");

        for (List<String> claim : List.of(List.<String>of(),
                List.of("--verify-line", "[INFO] BUILD FAILURE"),
                List.of("--verify-line", "[ERROR] Tests run: 5, Failures: 0, Errors: 0 BUILD SUCCESS"),
                List.of("--verify-line", "BUILD SUCCESS Tests run: 5, Failures: 1, Errors: 0"),
                List.of("--verify-line", "BUILD SUCCESS Tests run: 5, Failures: 0, Errors: 2"),
                List.of("--verify-line", "Tests run: 5, Failures: 0, Errors: 0"),
                List.of("--verify-line", PASS, "--no-verify-claim", "docs"),
                List.of("--no-verify-claim", " "))) {
            List<String> args = new ArrayList<>(List.of(tree.toString()));
            args.addAll(claim);

            Result result = Fixtures.run(new WorktreeLand(), main, args.toArray(String[]::new));

            assertEquals(1, result.exit(), claim + ": " + result.stdout());
            assertTrue(result.stderr().contains("REFUSED"), claim + ": " + result.stderr());
        }
        assertTrue(Fixtures.run(new WorktreeLand(), main, tree.toString()).stderr().contains("--verify-line"), "the refusal says what to pass");
        assertEquals(before, rev(main, "main"));
        assertFalse(Files.exists(root.resolve(".land-claims.tsv")));
    }

    @Test
    void landLogsTheVerifyLineOrTheNoVerifyReason() throws Exception {
        Path code = newTree("code");
        commitFile(code, "feature.txt", "f");
        assertEquals(0, Fixtures.run(new WorktreeLand(), main, code.toString(), "--verify-line", PASS).exit());
        Path docs = newTree("docs");
        commitFile(docs, "notes.md", "n");

        Result result = Fixtures.run(new WorktreeLand(), main, docs.toString(), "--no-verify-claim", "docs-only change");

        assertEquals(0, result.exit(), result.stderr());
        List<String> log = Files.readAllLines(root.resolve(".land-claims.tsv"));
        assertEquals(2, log.size(), log.toString());
        assertTrue(log.get(0).contains("\tcode\t") && log.get(0).endsWith("\tverify-line\t" + PASS), log.get(0));
        assertTrue(log.get(1).contains("\tdocs\t") && log.get(1).endsWith("\tno-verify-claim\tdocs-only change"), log.get(1));
    }

    @Test
    void landRefusesADirtyTree() throws Exception {
        Path tree = newTree("dirty");
        Files.writeString(tree.resolve("wip.txt"), "x");

        Result result = Fixtures.run(new WorktreeLand(), main, tree.toString(), "--verify-line", PASS);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("uncommitted"), result.stderr());
    }

    @Test
    void landMovesTheSubmoduleBranchFirstEvenWhenItHasMovedOn() throws Exception {
        Path tree = newTree("sub");
        commitFile(tree.resolve("lib"), "tree.txt", "t");
        git(tree, "add", "lib");
        git(tree, "commit", "-q", "-m", "bump lib");
        commitFile(main.resolve("lib"), "main.txt", "m"); // the submodule's branch moved too
        git(main, "add", "lib");
        git(main, "commit", "-q", "-m", "bump lib in main");

        Result result = Fixtures.run(new WorktreeLand(), main, tree.toString(), "--verify-line", PASS);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("submodules: lib"), result.stdout());
        assertEquals("t", Files.readString(main.resolve("lib/tree.txt")));
        assertEquals("m", Files.readString(main.resolve("lib/main.txt")));
        assertEquals(rev(main.resolve("lib"), "main"), rev(main, "HEAD:lib"));
        assertEquals("", Cmd.of("git", "-C", main.toString(), "status", "--porcelain").capture().orThrow());
    }

    @Test
    void envPrintsTheSandboxAndSessionExports() throws Exception {
        Path tree = newTree("env");

        Result result = Fixtures.run(new WorktreeEnv(), main, tree.resolve("lib").toString());

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("export SYN_WORKTREE_ROOT='" + root.resolve("env") + "'"), result.stdout());
        assertTrue(result.stdout().contains("SYN_PORT_OFFSET='100'") && result.stdout().contains("COMPOSE_PROJECT_NAME='syn-widget-env'"),
                result.stdout());
        assertEquals(1, Fixtures.run(new WorktreeEnv(), main, main.toString()).exit());
    }

    @Test
    void sweepRegistersATreeListsItAndLeavesAnotherRepositorysSandboxAlone() throws Exception {
        Path tree = newTree("agent-abc");
        commitFile(tree, "wip.txt", "w");
        Path foreign = Files.createDirectories(root.resolve("theirs/gadget"));
        Files.createDirectories(foreign.resolve(".git"));
        Files.writeString(root.resolve("theirs/.syn-session"), "name=theirs\nid=x\nrepo=" + temp.resolve("code/gadget") + "\n");

        Result registered = Fixtures.run(new WorktreeSweep(), main, "--register", "agent-abc", "--row", "T-1", "--state", "done-unlanded");
        Result fresh = Fixtures.run(new WorktreeSweep(), main, "--apply");

        assertTrue(Files.exists(tree), "a fresh tree waiting to be landed is kept: " + fresh.stdout());
        assertEquals(0, Fixtures.run(new WorktreeSweep(), main, "--register", "agent-abc", "--state", "abandoned").exit());
        Result listed = Fixtures.run(new WorktreeSweep(), main, "--apply");

        assertEquals(0, registered.exit(), registered.stderr());
        assertEquals(0, listed.exit(), listed.stderr());
        assertTrue(listed.stdout().contains("theirs  left alone: belongs to another repository"), listed.stdout());
        assertTrue(Files.exists(foreign), "another repository's sandbox is never removed");
        assertTrue(Files.exists(temp.resolve("archive")), "an own idle unlanded tree is archived first: " + listed.stdout());
        assertEquals(1, Fixtures.run(new WorktreeSweep(), main, "--register", "agent-abc", "--state", "bogus").exit());
    }

    @Test
    void tiersMatchWhatEachCommandDoes() {
        assertEquals(Tier.READ_ONLY, new WorktreeEnv().tier());
        assertEquals(Tier.LOCAL_MUTATE, new WorktreeCreate().tier());
        assertEquals(Tier.LOCAL_MUTATE, new WorktreeRemove().tier());
        assertEquals(Tier.LOCAL_MUTATE, new WorktreeLand().tier());
        WorktreeSweep sweep = new WorktreeSweep();
        new CommandLine(sweep).parseArgs();
        assertEquals(Tier.READ_ONLY, sweep.tierUnder(false));
        new CommandLine(sweep).parseArgs("--apply");
        assertEquals(Tier.LOCAL_MUTATE, sweep.tierUnder(false));
    }

    @Test
    void helpTextNamesNoPrivatePath() {
        for (Object command : List.of(new WorktreeCreate(), new WorktreeRemove(), new WorktreeLand(), new WorktreeSweep(), new WorktreeEnv())) {
            String help = new CommandLine(command).getUsageMessage();
            assertFalse(help.contains("/Users/") || help.contains("kb/") || help.contains("synergistically") || help.contains("MYENV"), help);
        }
    }
}
