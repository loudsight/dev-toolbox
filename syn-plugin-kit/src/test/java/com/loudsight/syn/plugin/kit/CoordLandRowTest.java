package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Temp main tree, worktree root and standalone kb clone; the real repo and kb are never touched. */
class CoordLandRowTest {

    private static final String PASS = "[INFO] BUILD SUCCESS Tests run: 12, Failures: 0, Errors: 0, Skipped: 0";

    private static final String PLAN = """
            # Coordinator task table

            ## Open items
            - [ ] Unrelated item (x; 2026-11-15)

            | id | status | class | serves | modules | blocked-by | sha | title | entry |
            |---|---|---|---|---|---|---|---|---|
            | T-A | running | tooling | - | - | - | - | goal a | entries/T-A.md |
            | T-B | ready | tooling | - | - | - | - | after T-A | entries/T-B.md |
            """;

    @TempDir
    Path temp;

    private Path main;
    private Path kb;
    private Path tree;
    private Path planFile;

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        return Cmd.of(command).discardErr().capture().orThrow().strip();
    }

    @BeforeEach
    void mainTreeTreeAndKb() throws Exception {
        Path real = temp.toRealPath();
        main = real.resolve("code/widget");
        kb = real.resolve("code/kb");
        Path wt = real.resolve("code/wt");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\nworktree.branch=main\n");
        Fixtures.write(main.resolve("base.txt"), "base\n");
        git(main, "init", "-q", "-b", "main");
        git(main, "config", "user.name", "t");
        git(main, "config", "user.email", "t@t");
        git(main, "add", ".");
        git(main, "commit", "-q", "-m", "base");
        assertEquals(0, Fixtures.run(new WorktreeCreate(), main, "land-a").exit());
        tree = wt.resolve("land-a/widget");
        git(tree, "config", "user.name", "t");
        git(tree, "config", "user.email", "t@t");
        Fixtures.write(tree.resolve("feature.txt"), "f\n");
        git(tree, "add", "feature.txt");
        git(tree, "commit", "-q", "-m", "feature");

        Files.createDirectories(kb);
        git(kb, "init", "-q", "-b", "master");
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
        planFile = kb.resolve("plans/coordinator-plan.md");
        Fixtures.write(planFile, PLAN);
        Fixtures.write(kb.resolve("plans/entries/T-A.md"), "# T-A\n");
        Fixtures.write(kb.resolve("plans/entries/T-B.md"), "# T-B\n");
        git(kb, "add", "plans/coordinator-plan.md", "plans/entries");
        git(kb, "commit", "-q", "-m", "plan");
    }

    private Result land(String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--plan", planFile.toString()));
        if (!all.contains("--serves") && !all.contains("--bare")) {
            all.addAll(List.of("--serves", "none", "--reason", "fixture"));
        }
        all.remove("--bare");
        return Fixtures.run(new CoordLandRow(), main, all.toArray(String[]::new));
    }

    private String masterHead() {
        return git(main, "rev-parse", "main");
    }

    @Test
    void landsTheRowsTreeClosesTheRowAndCommitsTheKbWithoutPushing() throws Exception {
        String before = git(kb, "rev-parse", "HEAD");

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", PASS);

        assertEquals(0, result.exit(), result.stderr() + result.stdout());
        assertEquals(git(tree, "rev-parse", "HEAD"), masterHead());
        assertEquals("f\n", Files.readString(main.resolve("feature.txt")));
        assertTrue(Files.readString(planFile).contains("| landed "), Files.readString(planFile));
        assertTrue(Files.readString(planFile).contains("| T-B |"));
        assertFalse(before.equals(git(kb, "rev-parse", "HEAD")), "the kb has a new commit");
        assertEquals("", git(kb, "status", "--porcelain", "--", "plans/coordinator-plan.md"));
    }

    @Test
    void aNonCodeRowLandsWithNoVerifyClaim() throws Exception {
        Result result = land("T-A", "--tree", tree.toString(), "--no-verify-claim", "kb-only row");

        assertEquals(0, result.exit(), result.stderr() + result.stdout());
        assertEquals(git(tree, "rev-parse", "HEAD"), masterHead());
    }

    @Test
    void withoutAVerifyLineOrNoVerifyClaimNothingIsLandedOrClosed() throws Exception {
        String master = masterHead();
        String kbHead = git(kb, "rev-parse", "HEAD");

        Result result = land("T-A", "--tree", tree.toString());

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("--verify-line"), result.stderr());
        assertEquals(master, masterHead());
        assertEquals(kbHead, git(kb, "rev-parse", "HEAD"));
        assertTrue(Files.readString(planFile).contains("| T-A |"));
    }

    @Test
    void anUntaggedRowIsRefusedBeforeAnythingIsLanded() throws Exception {
        String master = masterHead();
        String kbHead = git(kb, "rev-parse", "HEAD");

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", PASS, "--bare");

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("--serves none --reason"), result.stderr());
        assertEquals(master, masterHead());
        assertEquals(kbHead, git(kb, "rev-parse", "HEAD"));
        assertTrue(Files.readString(planFile).contains("| T-A |"));
    }

    @Test
    void bothClaimsAreRefusedLikewise() throws Exception {
        String master = masterHead();

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", PASS, "--no-verify-claim", "why");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("not both"), result.stderr());
        assertEquals(master, masterHead());
    }

    @Test
    void aVerifyLineWithFailuresIsRefusedByTheLandingAndTheRowStaysOpen() throws Exception {
        String master = masterHead();

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", "[ERROR] BUILD FAILURE Tests run: 3, Failures: 1, Errors: 0");

        assertEquals(1, result.exit());
        assertEquals(master, masterHead());
        assertTrue(Files.readString(planFile).contains("| T-A |"));
    }

    @Test
    void aDirtyTreeIsRefusedAndTheRowStaysOpen() throws Exception {
        Fixtures.write(tree.resolve("dirty.txt"), "d");
        String master = masterHead();

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", PASS);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("uncommitted"), result.stderr());
        assertEquals(master, masterHead());
        assertTrue(Files.readString(planFile).contains("| T-A |"));
    }

    @Test
    void aPlanWithNoEntryColumnIsRefusedBeforeLandingAndNamesTheRequiredShape() throws Exception {
        Fixtures.write(planFile, "| id | status | sha |\n|---|---|---|\n| T-A | ready | - |\n");
        String before = masterHead();

        Result result = land("T-A", "--tree", tree.toString(), "--verify-line", PASS);

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("naming entries/<ID>.md in each row"), result.stderr());
        assertEquals(before, masterHead());
    }

    @Test
    void anUnknownRowIsAUsageError() throws Exception {
        Result result = land("T-NOPE", "--tree", tree.toString(), "--verify-line", PASS);

        assertEquals(2, result.exit());
        assertTrue(result.stderr().contains("no row T-NOPE"), result.stderr());
    }

    @Test
    void aDryRunLandsAndClosesNothing() throws Exception {
        String master = masterHead();
        String kbHead = git(kb, "rev-parse", "HEAD");

        Result result = Fixtures.run(new CoordLandRow(), main, List.of(), true, "T-A", "--tree", tree.toString(), "--verify-line", PASS,
                "--plan", planFile.toString(), "--serves", "none", "--reason", "fixture");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(master, masterHead());
        assertEquals(kbHead, git(kb, "rev-parse", "HEAD"));
        assertTrue(Files.readString(planFile).contains("| T-A |"));
    }
}
