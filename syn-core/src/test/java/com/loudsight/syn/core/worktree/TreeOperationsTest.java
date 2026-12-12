package com.loudsight.syn.core.worktree;

import static com.loudsight.syn.core.worktree.WorktreeFixture.commitFile;
import static com.loudsight.syn.core.worktree.WorktreeFixture.git;
import static com.loudsight.syn.core.worktree.WorktreeFixture.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.ContentHasher;
import com.loudsight.syn.core.worktree.WorktreeFixture.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Create, land, remove and sweep over a repo named {@code widget} on branch {@code main}, with one submodule. */
class TreeOperationsTest {

    private static final String PASS = "[INFO] BUILD SUCCESS Tests run: 12, Failures: 0, Errors: 0, Skipped: 0";

    @TempDir
    Path temp;

    private WorktreeFixture fixture;
    private Path main;

    @BeforeEach
    void mainTree() throws IOException {
        fixture = new WorktreeFixture(temp);
        main = fixture.repository("widget");
        fixture.addSubmodule(main);
    }

    private WorktreeRegistry.Entry entry(String name) {
        return Objects.requireNonNull(WorktreeRegistry.load(fixture.root).get(name), () -> name + " is not registered");
    }

    private Result land(Path tree) {
        return run(main, context -> TreeLanding.land(context, tree, new TreeLanding.Claim(PASS, null)));
    }

    @Test
    void createMakesADetachedTreeWithItsOwnMavenRepoAndSubmodule() throws IOException {
        Path tree = fixture.newTree(main, "smoke");

        assertEquals("lib", Files.readString(tree.resolve("lib/lib.txt")));
        assertEquals(git(main, "rev-parse", "main"), git(tree, "rev-parse", "HEAD"));
        String config = Files.readString(tree.resolve(".mvn/maven.config"));
        assertTrue(config.contains("-Dmaven.repo.local=" + fixture.root.resolve("smoke/m2/repository")), config);
        assertEquals("", git(tree, "status", "--porcelain"));
        assertNotNull(WorktreeRegistry.load(fixture.root).get("smoke"));
    }

    @Test
    void createSeedsTheTreesSynCacheWithTheMainTreesHeadAndPluginsButNoStamp() throws IOException {
        Path cache = Files.createDirectories(main.resolve(".syn-cache"));
        Files.createDirectories(cache.resolve("lib"));
        Files.writeString(cache.resolve("lib/syn-cli.jar"), "head");
        Files.createDirectories(cache.resolve("plugins/kit"));
        Files.writeString(cache.resolve("plugins/kit/kit.jar"), "plugin");
        Files.writeString(cache.resolve("stamp"), "hash\n");

        Path tree = fixture.newTree(main, "seeded");

        assertEquals("head", Files.readString(tree.resolve(".syn-cache/lib/syn-cli.jar")));
        assertEquals("plugin", Files.readString(tree.resolve(".syn-cache/plugins/kit/kit.jar")));
        assertFalse(Files.exists(tree.resolve(".syn-cache/stamp")), "a stamp would vouch for sources the cache was not built from");
    }

    private Path freshMainCache(String stamp) throws IOException {
        Path cache = Files.createDirectories(main.resolve(".syn-cache"));
        Files.createDirectories(cache.resolve("lib"));
        Files.writeString(cache.resolve("lib/syn-cli.jar"), "head");
        Files.createDirectories(cache.resolve("plugins/kit"));
        Files.writeString(cache.resolve("plugins/kit/kit.jar"), "plugin");
        Files.writeString(cache.resolve("stamp"), stamp + "\n");
        return cache;
    }

    private Path treeWithSources(String name) {
        String before = System.getProperty(TreeCreation.SOURCES_PROPERTY);
        System.setProperty(TreeCreation.SOURCES_PROPERTY, "lib");
        try {
            return fixture.newTree(main, name);
        } finally {
            if (before == null) {
                System.clearProperty(TreeCreation.SOURCES_PROPERTY);
            } else {
                System.setProperty(TreeCreation.SOURCES_PROPERTY, before);
            }
        }
    }

    @Test
    void createStampsTheSeededCacheWhenTheTreesSourcesHashToTheMainStamp() throws IOException {
        String hash = new ContentHasher(main).hashModules(List.of("lib")).orElseThrow();
        freshMainCache(hash);

        Path tree = treeWithSources("fresh");

        assertEquals(hash + System.lineSeparator(), Files.readString(tree.resolve(".syn-cache/stamp")));
        assertEquals(hash, new ContentHasher(tree).hashModules(List.of("lib")).orElseThrow());
    }

    @Test
    void createDoesNotStampTheSeededCacheWhenTheTreesSourcesDifferFromTheMainStamp() throws IOException {
        String stale = new ContentHasher(main).hashModules(List.of("lib")).orElseThrow();
        freshMainCache(stale);
        commitFile(main.resolve("lib"), "lib.txt", "changed");
        git(main, "commit", "-q", "-am", "bump lib");

        Path tree = treeWithSources("stale");

        assertTrue(Files.exists(tree.resolve(".syn-cache/lib/syn-cli.jar")));
        assertFalse(Files.exists(tree.resolve(".syn-cache/stamp")), "the cache was built from other sources than the tree's");
    }

    @Test
    void createLeavesTheSynCacheAloneWhenTheMainTreeHasNoPlugins() throws IOException {
        Files.createDirectories(main.resolve(".syn-cache/lib"));

        Path tree = fixture.newTree(main, "unseeded");

        assertFalse(Files.exists(tree.resolve(".syn-cache")));
    }

    @Test
    void createMakesTheConfiguredTreeAndSandboxLinks() throws IOException {
        Files.writeString(Files.createDirectories(fixture.temp.resolve("code/notes")).resolve("n.md"), "n");
        Files.createDirectories(fixture.temp.resolve("code/tools"));
        Files.createSymbolicLink(main.resolve("notes"), fixture.temp.resolve("code/notes"));
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.branch=main\nworktree.link=notes\nworktree.sandbox-link.tools=../tools\n");
        git(main, "commit", "-q", "-am", "links");

        Path tree = fixture.newTree(main, "linked");

        assertEquals("n", Files.readString(tree.resolve("notes/n.md")));
        assertTrue(Files.isSymbolicLink(fixture.root.resolve("linked/tools")));
        assertEquals("", git(tree, "status", "--porcelain"));
    }

    @Test
    void aTrackedMavenConfigIsNotOverwritten() throws IOException {
        commitFile(main, ".mvn/maven.config", "-T1\n");

        Result created = run(main, context -> TreeCreation.create(context, "tracked", null));

        Path tree = fixture.root.resolve("tracked/widget");
        assertEquals(0, created.exit(), created.stderr());
        assertEquals("-T1\n", Files.readString(tree.resolve(".mvn/maven.config")));
        assertEquals("", git(tree, "status", "--porcelain"));
        assertTrue(created.stderr().contains(".mvn/maven.config is tracked"), created.stderr());
        assertEquals(tree.toString(), created.stdout().strip(), "stdout is the path only");
    }

    @Test
    void aCommittedLinkThatDanglesInTheTreeIsGivenItsTargetInTheSandbox() throws IOException {
        Path kb = Files.createDirectories(fixture.temp.resolve("code/kb"));
        Files.writeString(kb.resolve("note.md"), "n");
        Files.createSymbolicLink(main.resolve("kb"), Path.of("../kb"));
        git(main, "add", "-f", "kb");
        git(main, "commit", "-q", "-m", "kb link");

        Path tree = fixture.newTree(main, "withkb");

        assertTrue(Files.exists(tree.resolve("kb/note.md")), "the committed link resolves");
        assertEquals(kb, fixture.root.resolve("withkb/kb").toRealPath());
        assertEquals("", git(tree, "status", "--porcelain"));
        assertEquals(0, run(main, context -> TreeRemoval.remove(context, tree, false)).exit());
        assertEquals("n", Files.readString(kb.resolve("note.md")));
    }

    @Test
    void aDanglingLinkThatLeadsOutOfTheSandboxIsLeftAndReported() throws IOException {
        Files.createDirectories(fixture.temp.resolve("code/kb"));
        Files.createDirectories(main.resolve("docs"));
        Files.createSymbolicLink(main.resolve("docs/kb"), Path.of("../../kb"));
        Files.writeString(main.resolve(".syn/config.properties"), "worktree.branch=main\nworktree.link=docs/kb\n");
        git(main, "add", "-f", "docs/kb", ".syn/config.properties");
        git(main, "commit", "-q", "-m", "deeper link");
        Files.createDirectories(fixture.temp.resolve("kb"));

        Result created = run(main, context -> TreeCreation.create(context, "deep", null));

        assertEquals(0, created.exit(), created.stderr());
        assertTrue(Files.exists(fixture.root.resolve("deep/kb")), "../../kb from <tree>/docs is still inside the sandbox");

        Files.delete(main.resolve("docs/kb"));
        Files.createSymbolicLink(main.resolve("docs/kb"), Path.of("../../../kb"));
        git(main, "commit", "-q", "-am", "deeper still");

        Result outside = run(main, context -> TreeCreation.create(context, "outside", null));

        assertEquals(0, outside.exit(), outside.stderr());
        assertFalse(Worktrees.exists(fixture.root.resolve("kb")), "nothing is written beside the sandboxes");
        assertTrue(outside.stderr().contains("docs/kb dangles"), outside.stderr());
    }

    @Test
    void landMovesTheSubmoduleBranchFirstEvenWhenItHasMovedOn() throws IOException {
        Path tree = fixture.newTree(main, "sub");
        commitFile(tree.resolve("lib"), "tree.txt", "t");
        git(tree, "add", "lib");
        git(tree, "commit", "-q", "-m", "bump lib");
        commitFile(main.resolve("lib"), "main.txt", "m");
        git(main, "add", "lib");
        git(main, "commit", "-q", "-m", "bump lib in main");

        Result result = land(tree);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("on main of") && result.stdout().contains("submodules: lib"), result.stdout());
        assertEquals("t", Files.readString(main.resolve("lib/tree.txt")));
        assertEquals("m", Files.readString(main.resolve("lib/main.txt")));
        assertEquals(git(main.resolve("lib"), "rev-parse", "main"), git(main, "rev-parse", "main:lib"));
        assertEquals("", git(main, "status", "--porcelain"));
        assertEquals("landed", entry("sub").state());
        List<String> claims = Files.readAllLines(fixture.root.resolve(TreeLanding.CLAIMS_FILE));
        assertTrue(claims.get(0).endsWith("\tverify-line\t" + PASS), claims.toString());
    }

    @Test
    void landRefusesWhenTheMainTreeIsNotOnTheConfiguredBranch() throws IOException {
        Path tree = fixture.newTree(main, "branch");
        commitFile(tree, "feature.txt", "f");
        git(main, "switch", "-q", "-c", "side");

        Result result = land(tree);

        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("the main tree is not on main"), result.stderr());
    }

    @Test
    void aLandClaimMustShowAPassingVerifyOrGiveAReason() {
        assertNull(TreeLanding.claimProblem(PASS, null));
        assertNull(TreeLanding.claimProblem(null, "docs only"));
        for (String line : List.of("[INFO] BUILD FAILURE", "[ERROR] BUILD SUCCESS", "BUILD SUCCESS Failures: 1", "Tests run: 5, Failures: 0")) {
            assertNotNull(TreeLanding.claimProblem(line, null), line);
        }
        assertNotNull(TreeLanding.claimProblem(null, null));
        assertNotNull(TreeLanding.claimProblem(null, " "));
        assertNotNull(TreeLanding.claimProblem(PASS, "docs"));
    }

    @Test
    void removeRefusesDirtyAndUnlandedWorkUnlessForced() throws IOException {
        Path tree = fixture.newTree(main, "work");
        commitFile(tree, "wip.txt", "w");
        Files.writeString(tree.resolve("new.txt"), "x");

        Result refused = run(main, context -> TreeRemoval.remove(context, tree, false));

        assertEquals(1, refused.exit());
        assertTrue(refused.stderr().contains("uncommitted: ?? new.txt") && refused.stderr().contains("not on the main tree's main"),
                refused.stderr());
        assertEquals(0, run(main, context -> TreeRemoval.remove(context, tree, true)).exit());
        assertFalse(Files.exists(fixture.root.resolve("work")));
    }

    @Test
    void registerRecordsRowAndStateAndSweepArchivesAnAbandonedTree() throws IOException {
        Path tree = fixture.newTree(main, "agent-old");
        commitFile(tree, "wip.txt", "w");

        Result registered = run(main, context -> TreeSweep.register(context, "agent-old", "ROW-1", null, "abandoned"));
        assertEquals(0, registered.exit(), registered.stderr());
        assertEquals("ROW-1", entry("agent-old").row());
        assertEquals(1, run(main, context -> TreeSweep.register(context, "agent-old", null, null, "bogus")).exit());

        Result listed = run(main, context -> TreeSweep.sweep(context, false));
        assertTrue(Files.exists(tree), listed.stdout());

        Result applied = run(main, context -> TreeSweep.sweep(context, true));
        assertTrue(applied.stdout().contains("archived to ") && applied.stdout().contains("removed"), applied.stdout());
        assertFalse(Files.exists(fixture.root.resolve("agent-old")), applied.stdout());
        assertTrue(Files.exists(fixture.temp.resolve("archive").resolve(WorktreeArchive.INDEX)));
    }

    @Test
    void aTreeIsYoungUntilTheMinimumAgeAndWhenItsAgeIsUnknown() throws IOException {
        fixture.newTree(main, "young");
        Path sandbox = fixture.root.resolve("young");

        assertEquals(Duration.ofHours(TreeSweep.DEFAULT_MIN_AGE_HOURS), TreeSweep.minAge(main));
        assertTrue(TreeSweep.isYoung(sandbox, Duration.ofHours(1)));
        assertFalse(TreeSweep.isYoung(sandbox, Duration.ZERO));
        assertTrue(TreeSweep.isYoung(fixture.root.resolve("none"), Duration.ZERO));
    }
}
