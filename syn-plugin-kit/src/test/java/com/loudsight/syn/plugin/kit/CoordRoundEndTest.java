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

/** A temp main tree with a nested kb clone and a bare origin for it; the real repo and kb are never touched. */
class CoordRoundEndTest {

    private static final String PLAN = """
            # Coordinator task table

            ## Open items
            - [ ] item (src; 2026-11-25)

            | id | status | sha | title | entry | blocked-by |
            |---|---|---|---|---|---|
            | T-A | ready | - | goal | entries/T-A.md | - |
            """;

    private static final String DECISIONS = "kb/reports/coordinator-decisions.tsv";

    @TempDir
    Path temp;

    private Path main;
    private Path kb;
    private Path origin;

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        return Cmd.of(command).discardErr().capture().orThrow().strip();
    }

    @BeforeEach
    void mainWithKbAndOrigin() throws Exception {
        main = temp.resolve("main");
        kb = main.resolve("kb");
        origin = temp.resolve("kb-origin.git");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + temp.resolve("wt") + "\n");
        git(main, "init", "-q", "-b", "master");
        git(temp, "init", "-q", "--bare", origin.toString());
        Fixtures.entries(Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN));
        git(kb, "init", "-q", "-b", "master");
        // The command under test commits with plain git, and the machine may have no identity of its own.
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
        git(kb, "add", ".");
        git(kb, "commit", "-q", "-m", "plan");
        git(kb, "remote", "add", "origin", origin.toString());
        git(kb, "push", "-q", "-u", "origin", "master");
    }

    private Result roundEnd(String... args) throws Exception {
        return Fixtures.run(new CoordRoundEnd(), main, args);
    }

    private void logDecision(String id) throws Exception {
        assertEquals(0, Fixtures.run(new CoordLogDecision(), main, "--id", id, "--chose", "x", "--because", "y",
                "--flag-if", "z", "--touches", "tooling").exit());
    }

    private String remoteHead() {
        return git(origin, "rev-parse", "master");
    }

    @Test
    void sweepsChecksListsDecisionsThenCommitsAndPushesOnlyTheKbPaths() throws Exception {
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN + "\n");
        logDecision("T-DEC");
        Fixtures.write(kb.resolve("other.md"), "not mine");

        Result result = roundEnd();

        assertEquals(0, result.exit(), result.stderr() + result.stdout());
        assertTrue(result.stdout().contains("T-DEC"), result.stdout());
        assertTrue(result.stdout().contains("pushed kb"), result.stdout());
        assertEquals(git(kb, "rev-parse", "HEAD"), remoteHead());
        assertEquals("plans/coordinator-plan.md\nreports/coordinator-decisions.tsv",
                git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals("?? other.md", git(kb, "status", "--porcelain"));
    }

    @Test
    void theCommittedPathsFollowCoordPlanAndCoordDecisions() throws Exception {
        git(kb, "mv", "plans/coordinator-plan.md", "plans/team-plan.md");
        git(kb, "commit", "-q", "-m", "rename");
        git(kb, "push", "-q");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + temp.resolve("wt") + "\n"
                + "coord.plan=kb/plans/team-plan.md\ncoord.decisions=kb/reports/team-decisions.tsv\n");
        Fixtures.write(kb.resolve("plans/team-plan.md"), PLAN + "\n");
        logDecision("T-DEC");

        Result result = roundEnd();

        assertEquals(0, result.exit(), result.stderr() + result.stdout());
        assertEquals("plans/team-plan.md\nreports/team-decisions.tsv", git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals(git(kb, "rev-parse", "HEAD"), remoteHead());
    }

    @Test
    void aMalformedCoordSettingStopsTheRoundBeforeAnythingIsCommitted() throws Exception {
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + temp.resolve("wt") + "\ncoord.expedite.cap=lots\n");
        String committed = git(kb, "rev-parse", "HEAD");
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN + "\n");

        Result result = roundEnd();

        assertEquals(1, result.exit(), result.stderr() + result.stdout());
        assertTrue(result.stderr().contains("malformed setting"), result.stderr());
        assertEquals(committed, git(kb, "rev-parse", "HEAD"));
    }

    @Test
    void decisionsStayUnreportedUnlessMarkReportedIsGiven() throws Exception {
        logDecision("T-DEC");

        roundEnd("--no-push");
        assertTrue(Files.readString(main.resolve(DECISIONS)).endsWith("\tn\n"), Files.readString(main.resolve(DECISIONS)));

        Result marked = roundEnd("--no-push", "--mark-reported");

        assertEquals(0, marked.exit(), marked.stderr());
        assertTrue(marked.stdout().contains("T-DEC"), marked.stdout());
        assertTrue(Files.readString(main.resolve(DECISIONS)).endsWith("\ty\n"), Files.readString(main.resolve(DECISIONS)));
        assertEquals("", git(kb, "status", "--porcelain"));
    }

    @Test
    void aPlanDefectBlocksTheCommitAndThePush() throws Exception {
        String pushed = remoteHead();
        String committed = git(kb, "rev-parse", "HEAD");
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN.replace("| ready |", "| landed |"));

        Result result = roundEnd();

        assertEquals(1, result.exit());
        assertTrue(result.stdout().contains("finished-row"), result.stdout());
        assertTrue(result.stderr().contains("kb not committed or pushed"), result.stderr());
        assertEquals(committed, git(kb, "rev-parse", "HEAD"));
        assertEquals(pushed, remoteHead());
        assertFalse(git(kb, "status", "--porcelain").isEmpty());
    }

    @Test
    void noPushCommitsLocallyOnly() throws Exception {
        String pushed = remoteHead();
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN + "\n");

        Result result = roundEnd("--no-push");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(pushed, remoteHead());
        assertFalse(pushed.equals(git(kb, "rev-parse", "HEAD")));
    }

    @Test
    void anUnreachableOriginIsAFailureAndTheCommitIsKept() throws Exception {
        git(kb, "remote", "set-url", "origin", temp.resolve("missing.git").toString());
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN + "\n");

        Result result = roundEnd();

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("push failed"), result.stderr());
        assertEquals("", git(kb, "status", "--porcelain"));
    }

    @Test
    void aDryRunCommitsAndPushesNothing() throws Exception {
        String pushed = remoteHead();
        Fixtures.write(kb.resolve("plans/coordinator-plan.md"), PLAN + "\n");

        Result result = Fixtures.run(new CoordRoundEnd(), main, List.of(), true);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("would commit plans/coordinator-plan.md"), result.stdout());
        assertEquals(pushed, remoteHead());
        assertFalse(git(kb, "status", "--porcelain").isEmpty());
    }
}
