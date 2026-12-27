package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.core.ConsoleOutput;
import com.loudsight.syn.core.SynContext;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.core.coord.GitRunner;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A main tree with an origin, a standalone kb clone holding a synthetic plan; the real plan is never read. */
class CoordCloseRowTest {

    private static final String PLAN = """
            # Coordinator task table

            **Handover 2026-11-15 (state only).**

            ## Open items
            - [ ] T-A follow-up: confirm the thing (T-A; 2026-11-15)
            - [ ] Push @SHA@ when ready (worker; 2026-11-15)
            - [ ] Unrelated item (x; 2026-11-15)

            | id | goal | tree | status | sha | next action |
            |---|---|---|---|---|---|
            | T-A | goal a | @TREE@ | running | - | land |
            | T-B | goal b | - | ready | - | after T-A |
            """;

    @TempDir
    Path temp;

    private Path main;
    private Path wt;
    private Path kb;
    private Path planFile;

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        return Cmd.of(command).discardErr().capture().orThrow().strip();
    }

    @BeforeEach
    void mainKbAndOrigin() throws Exception {
        main = temp.resolve("code/widget");
        wt = temp.resolve("code/wt");
        kb = temp.resolve("code/kb");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\n");
        Fixtures.write(main.resolve(".gitignore"), ".syn-cache/\n");
        Fixtures.write(main.resolve("base.txt"), "base\n");
        git(main, "init", "-q", "-b", "master");
        git(main, "config", "user.name", "t");
        git(main, "config", "user.email", "t@t");
        git(main, "add", ".");
        git(main, "commit", "-q", "-m", "base");
        Path origin = temp.resolve("origin.git");
        git(temp, "init", "-q", "--bare", origin.toString());
        git(main, "remote", "add", "origin", origin.toString());
        git(main, "push", "-q", "origin", "master");

        Files.createDirectories(kb);
        git(kb, "init", "-q", "-b", "master");
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
        planFile = kb.resolve("plans/coordinator-plan.md");
    }

    /** Commits {@code file} on main's master and returns the full sha. */
    private String commit(String file, String content, String subject) throws Exception {
        Fixtures.write(main.resolve(file), content);
        git(main, "add", file);
        git(main, "commit", "-q", "-m", subject);
        return git(main, "rev-parse", "HEAD");
    }

    private void writePlan(String tree, String sha) throws Exception {
        writePlan(PLAN.replace("@TREE@", tree).replace("@SHA@", sha.substring(0, 8)));
    }

    private void writePlan(String content) throws Exception {
        Fixtures.write(planFile, content);
        git(kb, "add", "plans/coordinator-plan.md");
        git(kb, "commit", "-q", "-m", "plan");
    }

    private Result close(String... args) throws Exception {
        return close(new CoordCloseRow(), args);
    }

    /** Fixture rows mostly carry no serves tag; they close with the explicit excuse unless the test passes --serves. */
    private Result close(CoordCloseRow command, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(args));
        if (!all.contains("--serves") && !all.contains("--bare")) {
            all.addAll(List.of("--serves", "none", "--reason", "fixture"));
        }
        all.remove("--bare");
        all.add("--plan");
        all.add(planFile.toString());
        return Fixtures.run(command, main, all.toArray(String[]::new));
    }

    private String plan() throws Exception {
        return Files.readString(planFile);
    }

    private static String rowLine(String content, String id) {
        return content.lines().filter(line -> line.startsWith("| " + id + " ")).findFirst().orElse("");
    }

    @Test
    void aDryRunShowsTheDiffAndChangesNothing() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        byte[] before = Files.readAllBytes(planFile);

        Result result = close("T-A", "--sha", sha);

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("row: T-A running -> landed"), result.stdout());
        assertTrue(result.stdout().contains("-| T-A | goal a | - | running | - | land |"), result.stdout());
        assertTrue(result.stdout().contains("+| T-A | goal a | - | landed "), result.stdout());
        assertTrue(result.stdout().contains("`" + sha.substring(0, 8) + "`"), result.stdout());
        assertArrayEquals(before, Files.readAllBytes(planFile));
    }

    @Test
    void aRepoOnMainClosesAgainstWorktreeBranchAndReportsItsOriginAsPushed() throws Exception {
        git(main, "branch", "-m", "main");
        git(main, "push", "-q", "origin", "main");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\nworktree.branch=main\n");
        String sha = commit("work.txt", "w\n", "T-A: work");
        git(main, "push", "-q", "origin", "main");
        writePlan("-", sha);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("pushed: yes"), result.stdout());
        assertTrue(rowLine(plan(), "T-A").contains("| landed "), plan());
    }

    @Test
    void aShaOffTheConfiguredBranchIsRefusedNamingThatBranch() throws Exception {
        git(main, "branch", "-m", "main");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\nworktree.branch=main\n");
        git(main, "checkout", "-q", "-b", "side");
        String sha = commit("side.txt", "s\n", "T-A: side");
        git(main, "checkout", "-q", "main");
        writePlan("-", sha);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("is not on main"), result.stderr());
    }

    @Test
    void aMalformedCoordSettingIsAUsageError() throws Exception {
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\ncoord.expedite.cap=lots\n");
        writePlan("-", commit("work.txt", "w\n", "T-A: work"));

        Result result = close("T-A", "--apply");

        assertEquals(2, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stderr().contains("coord."), result.stderr());
    }

    @Test
    void applySetsTheStatusAndShaAndKeepsEveryOtherLine() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        String before = plan();

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        String after = plan();
        String row = rowLine(after, "T-A");
        assertTrue(row.contains("| landed ") && row.contains("`" + sha.substring(0, 8) + "`"), row);
        List<String> unchanged = new ArrayList<>(before.lines().toList());
        unchanged.remove(rowLine(before, "T-A"));
        List<String> rest = new ArrayList<>(after.lines().toList());
        rest.remove(row);
        assertEquals(unchanged, rest);
    }

    @Test
    void anUnknownRowIsRefused() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);

        Result result = close("T-Z", "--sha", sha);

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("no row T-Z"), result.stderr());
    }

    @Test
    void openItemsNeedEvidenceToBeRemoved() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(plan().contains("T-A follow-up") && plan().contains("Push " + sha.substring(0, 8)), plan());
        assertTrue(result.stdout().contains("needs-evidence: line 6"), result.stdout());
        assertTrue(result.stdout().contains("line 7"), result.stdout());
        assertTrue(result.stdout().contains("ticked: 0"), result.stdout());
    }

    @Test
    void anOpenItemWithEvidenceIsRemovedAndTheEvidencePrinted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);

        Result result = close("T-A", "--sha", sha, "--evidence", "follow-up=verifier 12 tests pass", "--evidence", "7=on origin", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertFalse(plan().contains("T-A follow-up"), plan());
        assertFalse(plan().contains("Push " + sha.substring(0, 8)), plan());
        assertTrue(plan().contains("Unrelated item"), plan());
        assertTrue(result.stdout().contains("ticked: 2"), result.stdout());
        assertTrue(result.stdout().contains("verifier 12 tests pass") && result.stdout().contains("on origin"), result.stdout());
    }

    @Test
    void anOpenItemRemovedOnEvidenceIsSavedToTheDoneArchiveAndCommitted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        CoordCloseRow command = new CoordCloseRow();
        command.writes.environmentSession = () -> "sess-1";

        Result result = close(command, "T-A", "--sha", sha, "--evidence", "follow-up=12 tests pass", "--evidence", "7=on origin",
                "--today", "2026-11-20", "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        String archive = Files.readString(planFile.resolveSibling("archive/coordinator-done.md"));
        assertTrue(archive.startsWith("# Coordinator done, session sess-1\n"), archive);
        assertTrue(archive.contains("T-A follow-up") && archive.contains("| evidence: 12 tests pass (closed 2026-11-20)"), archive);
        assertTrue(archive.contains("| evidence: on origin (closed 2026-11-20)") && !archive.contains("- [ ]"), archive);
        assertTrue(git(kb, "show", "--name-only", "--format=", "HEAD").contains("archive/coordinator-done.md"), result.stdout());
    }

    @Test
    void evidenceForNoCandidateItemIsRefused() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        byte[] before = Files.readAllBytes(planFile);

        Result result = close("T-A", "--sha", sha, "--evidence", "Unrelated=done", "--apply");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("Unrelated"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(planFile));
    }

    @Test
    void aRowStillNamedIsKeptMarkedAndSaysWhatNamesIt() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("landed"), plan());
        assertTrue(result.stdout().contains("dependants: row T-B (line 13) names it; open item line 6 names it"),
                result.stdout());
        assertTrue(result.stdout().contains("row kept, marked landed"), result.stdout());
    }

    @Test
    void aRowNothingNamesIsDeletedByDefault() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(PLAN.replace("@TREE@", "-").replace("@SHA@", sha.substring(0, 8)).replace("after T-A", "dispatch"));

        Result result = close("T-A", "--sha", sha, "--evidence", "6=done", "--evidence", "7=pushed", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals("", rowLine(plan(), "T-A"), plan());
        assertTrue(rowLine(plan(), "T-B").contains("dispatch"), plan());
        assertTrue(result.stdout().contains("row: T-A running -> deleted"), result.stdout());
        assertFalse(result.stdout().contains("dependants:"), result.stdout());
    }

    @Test
    void aDroppedRowNothingNamesIsDeletedByDefaultAndTheCheckThenPasses() throws Exception {
        writePlan(GUARDED.replace("- [ ] T-A: OWNER: decide the rollout (x; 2026-11-25)\n", "")
                .replace("| go | T-A |", "| go | - |"));

        Result result = close("T-A", "--status", "dropped", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals("", rowLine(plan(), "T-A"), plan());
        assertTrue(result.stdout().contains("row: T-A running -> deleted"), result.stdout());
        String lint = Fixtures.run(new CoordCheckPlan(), main, planFile.toString()).stdout();
        assertFalse(lint.contains("finished-row"), lint);
    }

    @Test
    void aKeptRowIsDeletedByTheNextRunOnceNothingNamesIt() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        close("T-A", "--sha", sha, "--apply", "--commit-kb");
        writePlan(plan().replace("after T-A", "dispatch"));

        Result result = close("T-A", "--evidence", "6=done", "--evidence", "7=pushed", "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals("", rowLine(plan(), "T-A"), plan());
        assertTrue(result.stdout().contains("row: T-A landed -> deleted"), result.stdout());
        assertEquals("", git(kb, "status", "--porcelain", "--", "plans/coordinator-plan.md"));
    }

    private static final String GUARDED = """
            # Coordinator task table

            ## Open items
            - [ ] T-A: OWNER: decide the rollout (x; 2026-11-25)

            | id | goal | tree | status | sha | next action | blocked-by |
            |---|---|---|---|---|---|---|
            | T-A | goal a | - | running | - | land | - |
            | T-B | goal b | - | ready | - | go | T-A |
            """;

    @Test
    void aRowAnotherRowDependsOnIsKeptWithTheReasonUnlessForced() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(GUARDED.replace("- [ ] T-A: OWNER: decide the rollout (x; 2026-11-25)\n", ""));

        Result kept = close("T-A", "--sha", sha, "--apply", "--commit-kb");

        assertEquals(0, kept.exit(), kept.stdout() + kept.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("| landed "), plan());
        assertTrue(kept.stdout().contains("lists it in blocked-by") && kept.stdout().contains("row T-B"), kept.stdout());
        assertTrue(kept.stdout().contains("--force"), kept.stdout());

        Result forced = close("T-A", "--sha", sha, "--force", "--apply");

        assertEquals(0, forced.exit(), forced.stdout() + forced.stderr());
        assertEquals("", rowLine(plan(), "T-A"), plan());
        assertTrue(forced.stdout().contains("lists it in blocked-by"), forced.stdout());
        assertTrue(forced.stdout().contains("row deleted anyway (--force)"), forced.stdout());
    }

    @Test
    void aRowNamedByAnOwnerOpenItemIsKeptWithTheReason() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(GUARDED.replace("| T-B | goal b | - | ready | - | go | T-A |", "| T-B | goal b | - | ready | - | go | - |"));

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("| landed "), plan());
        assertTrue(plan().contains("OWNER: decide the rollout"), plan());
        assertTrue(result.stdout().contains("open item line 4 carries an owner decision or unproven claim"),
                result.stdout());
    }

    @Test
    void landingARowAnotherRowDependsOnIsStillAllowed() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(GUARDED);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("landed"), plan());
    }

    @Test
    void aShaNotOnMasterIsRefused() throws Exception {
        String base = commit("work.txt", "w\n", "T-A: work");
        String stray = git(main, "commit-tree", "HEAD^{tree}", "-p", base, "-m", "stray");
        writePlan("-", base);

        Result result = close("T-A", "--sha", stray, "--apply");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("not on master"), result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("running"), plan());
    }

    @Test
    void theShaResolvesFromTheTreeHeadByPatchIdAfterARebase() throws Exception {
        Path tree = temp.resolve("code/wt/x/widget");
        git(main, "worktree", "add", "-q", "--detach", tree.toString());
        Fixtures.write(tree.resolve("feature.txt"), "f\n");
        git(tree, "add", "feature.txt");
        git(tree, "commit", "-q", "-m", "T-A: feature");
        String preRebase = git(tree, "rev-parse", "HEAD");
        commit("other.txt", "o\n", "other work");
        git(main, "cherry-pick", preRebase);
        String landed = git(main, "rev-parse", "HEAD");
        writePlan(tree.toString(), landed);

        Result result = close("T-A", "--tree", tree.toString());

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("sha: " + landed.substring(0, 8)), result.stdout());
        assertTrue(result.stdout().contains("`" + landed.substring(0, 8) + "`"), result.stdout());
    }

    @Test
    void anAmbiguousPatchIdMatchIsRefused() throws Exception {
        Path tree = temp.resolve("code/wt/x/widget");
        git(main, "worktree", "add", "-q", "--detach", tree.toString());
        Fixtures.write(tree.resolve("feature.txt"), "f\n");
        git(tree, "add", "feature.txt");
        git(tree, "commit", "-q", "-m", "T-A: feature");
        String preRebase = git(tree, "rev-parse", "HEAD");
        commit("other.txt", "o\n", "other work");
        git(main, "cherry-pick", preRebase);
        git(main, "revert", "--no-edit", "HEAD");
        git(main, "cherry-pick", preRebase);
        writePlan(tree.toString(), preRebase);

        Result result = close("T-A", "--tree", tree.toString());

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("2 commits on master match"), result.stderr());
    }

    @Test
    void aDirtyPlanFileIsRefused() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        Files.writeString(planFile, plan() + "hand edit\n");
        byte[] before = Files.readAllBytes(planFile);

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("uncommitted changes"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(planFile));
    }

    @Test
    void aDirtyMainTreeFileTheRowTouchedIsRefusedAnUnrelatedOneIsOnlyListed() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        Files.writeString(main.resolve("base.txt"), "changed\n");

        Result unrelated = close("T-A", "--sha", sha);
        assertEquals(0, unrelated.exit(), unrelated.stderr());
        assertTrue(unrelated.stdout().contains("base.txt"), unrelated.stdout());

        Files.writeString(main.resolve("work.txt"), "changed\n");
        Result overlapping = close("T-A", "--sha", sha, "--apply");
        assertEquals(1, overlapping.exit());
        assertTrue(overlapping.stderr().contains("work.txt"), overlapping.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("running"), plan());
    }

    @Test
    void pushedIsReportedAgainstOriginMasterWithoutFetching() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);

        assertTrue(close("T-A", "--sha", sha).stdout().contains("pushed: no"));
        git(main, "push", "-q", "origin", "master");
        assertTrue(close("T-A", "--sha", sha).stdout().contains("pushed: yes"));
    }

    @Test
    void anOpenItemSayingNotPushedForAPushedShaIsLinted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        git(main, "push", "-q", "origin", "master");
        writePlan(PLAN.replace("@TREE@", "-").replace("Push @SHA@ when ready", sha.substring(0, 8) + " not pushed yet"));

        Result result = close("T-A", "--sha", sha);

        assertTrue(result.stdout().contains("lint:") && result.stdout().contains("says not pushed"), result.stdout());
    }

    @Test
    void commitKbStagesOnlyThePlanAndNeverPushes() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        Fixtures.write(kb.resolve("other.md"), "other\n");
        git(kb, "add", "other.md");
        List<List<String>> calls = Collections.synchronizedList(new ArrayList<>());
        CoordCloseRow command = new CoordCloseRow();
        command.git = (dir, stdin, args) -> {
            calls.add(args);
            return GitRunner.REAL.run(dir, stdin, args);
        };

        Result result = close(command, "T-A", "--sha", sha, "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals("coordinator-plan: close T-A (" + sha.substring(0, 8) + ")", git(kb, "log", "-1", "--format=%s"));
        assertEquals("plans/coordinator-plan.md", git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals("A  other.md", git(kb, "status", "--porcelain"));
        assertTrue(calls.stream().noneMatch(args -> args.contains("push")), calls.toString());
        assertTrue(result.stdout().contains("git -C " + kb + " push"), result.stdout());
    }

    private static final String POINTER_PLAN = """
            # Coordinator task table

            ## Open items
            - [ ] Unrelated item (x; 2026-11-15)

            | id | status | class | serves | modules | blocked-by | sha | title | entry |
            |---|---|---|---|---|---|---|---|---|
            | T-A | ready | tooling | none | - | - | - | goal a | entries/T-A.md |
            | T-B | ready | tooling | none | - | @DEP@ | - | goal b | entries/T-B.md |
            """;

    private void writePointerPlan(String dependency) throws Exception {
        Fixtures.write(kb.resolve("plans/entries/T-A.md"), "# T-A\n");
        Fixtures.write(kb.resolve("plans/entries/T-B.md"), "# T-B\n");
        git(kb, "add", "plans/entries");
        writePlan(POINTER_PLAN.replace("@DEP@", dependency));
    }

    @Test
    void deletingAPointerRowDeletesItsEntryFileAndCommitsBoth() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePointerPlan("-");

        Result dry = close("T-A", "--sha", sha, "--commit-kb");
        assertTrue(Files.exists(kb.resolve("plans/entries/T-A.md")), dry.stdout());
        assertTrue(dry.stdout().contains("plans/entries/T-A.md"), dry.stdout());

        Result result = close("T-A", "--sha", sha, "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals("", rowLine(plan(), "T-A"), plan());
        assertFalse(Files.exists(kb.resolve("plans/entries/T-A.md")));
        assertTrue(Files.exists(kb.resolve("plans/entries/T-B.md")));
        List<String> committed = git(kb, "show", "--name-only", "--format=", "HEAD").lines().toList();
        assertTrue(committed.contains("plans/coordinator-plan.md") && committed.contains("plans/entries/T-A.md"),
                committed.toString());
        assertEquals("", git(kb, "status", "--porcelain"));
        Result lint = Fixtures.run(new CoordCheckPlan(), main, planFile.toString());
        assertFalse(lint.stdout().contains("entry-orphan"), lint.stdout());
    }

    @Test
    void aHeldPointerRowKeepsItsEntryFile() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePointerPlan("T-A");

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("lists it in blocked-by"), result.stdout());
        assertTrue(rowLine(plan(), "T-A").startsWith("| T-A | landed "), plan());
        assertTrue(Files.exists(kb.resolve("plans/entries/T-A.md")));
    }

    @Test
    void anEntryFileWithUncommittedEditsIsNotDeleted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePointerPlan("-");
        Path entry = Fixtures.write(kb.resolve("plans/entries/T-A.md"), "# T-A\nnotes not yet committed\n");
        String before = plan();

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("entries/T-A.md has uncommitted changes"), result.stderr());
        assertEquals(before, plan());
        assertTrue(Files.readString(entry).contains("notes not yet committed"));
    }

    @Test
    void withoutCommitKbNothingIsCommitted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        String head = git(kb, "rev-parse", "HEAD");

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(head, git(kb, "rev-parse", "HEAD"));
        assertTrue(result.stdout().contains("kb: not requested"), result.stdout());
    }

    /** A worktree-create tree whose one commit is on main's master, backdated past the sweep's minimum age when {@code old}. */
    private Path landedTree(String name, boolean old) throws Exception {
        Fixtures.run(new WorktreeCreate(), main, name);
        Path tree = wt.resolve(name + "/widget");
        Fixtures.write(tree.resolve(name + ".txt"), name + "\n");
        git(tree, "add", name + ".txt");
        git(tree, "commit", "-q", "-m", "T-A: " + name);
        git(main, "merge", "-q", "--ff-only", git(tree, "rev-parse", "HEAD"));
        if (old) {
            Path session = wt.resolve(name + "/.syn-session");
            Files.writeString(session, Files.readString(session).replaceAll("(?m)^created=.*$",
                    "created=" + java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).minusHours(48)));
        }
        return tree;
    }

    @Test
    void aLandedCleanOldTreeIsRemovedOnlyWithApply() throws Exception {
        Path tree = landedTree("done", true);
        writePlan(tree.toString(), git(tree, "rev-parse", "HEAD"));

        Result dry = close("T-A", "--tree", tree.toString());
        assertTrue(dry.stdout().contains("trees: would remove"), dry.stdout());
        assertTrue(Files.exists(tree));

        Result applied = close("T-A", "--tree", tree.toString(), "--apply");
        assertEquals(0, applied.exit(), applied.stdout() + applied.stderr());
        assertFalse(Files.exists(wt.resolve("done")));
        assertTrue(applied.stdout().contains("trees: removed"), applied.stdout());
    }

    @Test
    void youngDirtyAndUnlandedTreesAreKept() throws Exception {
        Path young = landedTree("young", false);
        writePlan(young.toString(), git(young, "rev-parse", "HEAD"));
        // --commit-kb each time: an applied but uncommitted plan edit makes the next close refuse (dirty plan).
        Result keptYoung = close("T-A", "--tree", young.toString(), "--apply", "--commit-kb");
        assertTrue(keptYoung.stdout().contains("kept(YOUNG"), keptYoung.stdout());
        assertTrue(Files.exists(young));

        Path dirty = landedTree("dirty", true);
        Files.writeString(dirty.resolve("scratch.txt"), "x");
        Result keptDirty = close("T-A", "--tree", dirty.toString(), "--apply", "--commit-kb");
        assertTrue(keptDirty.stdout().contains("kept(DIRTY"), keptDirty.stdout());
        assertTrue(Files.exists(dirty));

        Path unlanded = landedTree("unlanded", true);
        String landed = git(unlanded, "rev-parse", "HEAD");
        Fixtures.write(unlanded.resolve("more.txt"), "m\n");
        git(unlanded, "add", "more.txt");
        git(unlanded, "commit", "-q", "-m", "unlanded more");
        Result keptUnlanded = close("T-A", "--sha", landed, "--tree", unlanded.toString(), "--apply", "--commit-kb");
        assertTrue(keptUnlanded.stdout().contains("kept(UNLANDED"), keptUnlanded.stdout());
        assertTrue(Files.exists(unlanded));
    }

    @Test
    void aDroppedRowsTreeIsNeverRemoved() throws Exception {
        Path tree = landedTree("gone", true);
        writePlan(tree.toString(), git(tree, "rev-parse", "HEAD"));

        Result result = close("T-A", "--status", "dropped", "--tree", tree.toString(), "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(Files.exists(tree));
        assertTrue(rowLine(plan(), "T-A").contains("dropped"), plan());
        assertTrue(result.stdout().contains("worktree-remove " + tree), result.stdout());
    }

    @Test
    void onlyOldUncitedDeployLogsAndCookieJarsAreDeleted() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(PLAN.replace("@TREE@", "-").replace("@SHA@", sha.substring(0, 8))
                .replace("Unrelated item", "Unrelated item, logs deploy-cited.log"));
        FileTime old = FileTime.from(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).minusDays(20).toInstant());
        Path uncited = Fixtures.write(main.resolve(".syn-cache/deploy-logs/deploy-old.log"), "x");
        Path cited = Fixtures.write(main.resolve(".syn-cache/deploy-logs/deploy-cited.log"), "x");
        Path fresh = Fixtures.write(main.resolve(".syn-cache/deploy-logs/deploy-new.log"), "x");
        Path elsewhere = Fixtures.write(main.resolve(".syn-cache/other/deploy-old.log"), "x");
        Path cookies = Fixtures.write(main.resolve(".syn-cache/test-sessions/s1.cookies"), "x");
        for (Path file : List.of(uncited, cited, elsewhere)) {
            Files.setLastModifiedTime(file, old);
        }

        Result dry = close("T-A", "--sha", sha);
        assertTrue(dry.stdout().contains("files: would delete 2"), dry.stdout());
        assertTrue(Files.exists(uncited) && Files.exists(cookies));

        Result applied = close("T-A", "--sha", sha, "--apply");

        assertEquals(0, applied.exit(), applied.stderr());
        assertTrue(applied.stdout().contains("files: deleted 2"), applied.stdout());
        assertFalse(Files.exists(uncited));
        assertFalse(Files.exists(cookies));
        assertTrue(Files.exists(cited) && Files.exists(fresh) && Files.exists(elsewhere));
    }

    @Test
    void aPlanThatDoesNotRoundTripIsRefusedBeforeWriting() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        String content = PLAN.replace("@TREE@", "-").replace("@SHA@", sha.substring(0, 8));
        byte[] bytes = (content + "bad byte: ").getBytes(StandardCharsets.UTF_8);
        byte[] withInvalid = java.util.Arrays.copyOf(bytes, bytes.length + 2);
        withInvalid[bytes.length] = (byte) 0xFF;
        withInvalid[bytes.length + 1] = '\n';
        Files.createDirectories(kb.resolve("plans"));
        Files.write(planFile, withInvalid);
        git(kb, "add", "plans/coordinator-plan.md");
        git(kb, "commit", "-q", "-m", "plan");

        Result result = close("T-A", "--sha", sha, "--apply");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("round trip"), result.stderr());
        assertArrayEquals(withInvalid, Files.readAllBytes(planFile));
    }

    @Test
    void jsonEmitsTheSameFields() throws Exception {
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan("-", sha);
        CoordCloseRow command = new CoordCloseRow();
        new CommandLine(command).parseArgs("T-A", "--sha", sha, "--plan", planFile.toString(),
                "--serves", "none", "--reason", "fixture");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        SynContext context = new SynContext(main, true, false,
                new ConsoleOutput(true, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));

        assertEquals(0, command.run(context), err.toString(StandardCharsets.UTF_8));

        JsonNode json = JsonMapper.builder().build().readTree(out.toString(StandardCharsets.UTF_8));
        assertEquals("T-A", json.path("row").asString(""));
        assertEquals("landed", json.path("newStatus").asString(""));
        assertEquals(sha.substring(0, 8), json.path("sha").asString(""));
        assertEquals("no", json.path("pushed").asString(""));
        assertTrue(json.path("diff").asString("").contains("+| T-A"), json.toString());
    }

    private static final String LEDGER_PLAN = """
            # Coordinator task table

            ## Open items
            - [ ] Unrelated item (x; 2026-11-15)

            | id | goal | tree | status | sha | next action | serves | blocked-by |
            |---|---|---|---|---|---|---|---|
            | T-A | goal a | - | running | - | land | obj-revenue, step-pay | - |
            | T-B | goal b | - | ready | - | after T-A | - | T-A |
            | T-C | goal c | - | ready | - | after T-A and T-D | - | T-A; T-D |
            | T-D | goal d | - | running | - | land | - | - |
            | T-E | goal e | - | ready | - | after T-A | - | T-A; T-F |
            | T-F | goal f | - | landed | `abcdef12` | - | - | - |
            """;

    private static final String HEADER = "date\tentry\tsha\tserves\n";

    private Path ledger = Path.of("unset");

    /** The ledger plan in kb and {@code coord.ledger} pointing into kb; returns the landed sha. */
    private String ledgerSetUp() throws Exception {
        ledger = kb.resolve("plans/landed-ledger.tsv");
        Fixtures.write(main.resolve(".syn/config.properties"), "worktree.root=" + wt + "\ncoord.ledger=" + ledger + "\n");
        String sha = commit("work.txt", "w\n", "T-A: work");
        writePlan(LEDGER_PLAN);
        return sha;
    }

    private void commitLedger(String content) throws Exception {
        Fixtures.write(ledger, content);
        git(kb, "add", "plans/landed-ledger.tsv");
        git(kb, "commit", "-q", "-m", "ledger");
    }

    @Test
    void aLandedDryRunShowsTheLedgerLineAndWritesNothing() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("ledger: would add 2026-11-20\tT-A\t" + sha.substring(0, 8)
                + "\tobj-revenue,step-pay"), result.stdout());
        assertFalse(Files.exists(ledger));
    }

    @Test
    void aLandedApplyCreatesTheLedgerWithItsHeader() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals(HEADER + "2026-11-20\tT-A\t" + sha.substring(0, 8) + "\tobj-revenue,step-pay\n",
                Files.readString(ledger));
        assertTrue(result.stdout().contains("ledger: added "), result.stdout());
    }

    @Test
    void aLandedRowWithoutServesIsRefusedWithExitFourAndNothingWritten() throws Exception {
        String sha = ledgerSetUp();
        writePlan(LEDGER_PLAN.replace("| obj-revenue, step-pay |", "| - |"));
        String planBefore = plan();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--apply", "--bare");

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("--serves none --reason"), result.stderr());
        assertEquals(planBefore, plan());
        assertFalse(Files.exists(ledger));
    }

    @Test
    void aDryRunOfAnUntaggedLandedRowIsRefusedToo() throws Exception {
        String sha = ledgerSetUp();
        writePlan(LEDGER_PLAN.replace("| obj-revenue, step-pay |", "| none |"));

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--bare");

        assertEquals(4, result.exit(), result.stderr());
    }

    @Test
    void serveNoneWithAReasonLedgersTheExcuse() throws Exception {
        String sha = ledgerSetUp();
        writePlan(LEDGER_PLAN.replace("| obj-revenue, step-pay |", "| - |"));

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--apply", "--serves", "none", "--reason",
                "owner utility");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(HEADER + "2026-11-20\tT-A\t" + sha.substring(0, 8) + "\tnone: owner utility\n",
                Files.readString(ledger));
    }

    @Test
    void theServesEscapeIsMalformedWithoutNoneOrWithoutAReason() throws Exception {
        String sha = ledgerSetUp();
        writePlan(LEDGER_PLAN.replace("| obj-revenue, step-pay |", "| - |"));

        assertEquals(2, close("T-A", "--sha", sha, "--serves", "none").exit());
        assertEquals(2, close("T-A", "--sha", sha, "--serves", "obj-x", "--reason", "r").exit());
        assertEquals(2, close("T-A", "--sha", sha, "--reason", "r", "--bare").exit());
    }

    @Test
    void theSameEntryAndShaIsNeverLedgeredTwice() throws Exception {
        String sha = ledgerSetUp();
        String existing = HEADER + "2026-11-19\tT-A\t" + sha.substring(0, 8) + "\tobj-revenue,step-pay\n";
        commitLedger(existing);

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals(existing, Files.readString(ledger));
        assertTrue(result.stdout().contains("ledger: already has T-A " + sha.substring(0, 8)), result.stdout());
    }

    @Test
    void anExternalShaIsAcceptedAndRecordedInThePlanAndTheLedger() throws Exception {
        ledgerSetUp();

        Result result = close("T-A", "--sha", "1b80a155", "--external-repo", "loudsight/ai-dev-kit", "--today", "2026-11-20",
                "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("| landed ") && rowLine(plan(), "T-A").contains("`loudsight/ai-dev-kit@1b80a155`"),
                plan());
        assertEquals(HEADER + "2026-11-20\tT-A\tloudsight/ai-dev-kit@1b80a155\tobj-revenue,step-pay\n", Files.readString(ledger));
    }

    @Test
    void withoutTheExternalFlagAnUnknownShaIsStillRefused() throws Exception {
        ledgerSetUp();

        Result result = close("T-A", "--sha", "1b80a155", "--apply");

        assertEquals(1, result.exit());
        assertTrue(result.stderr().contains("no commit 1b80a155"), result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("running"), plan());
    }

    @Test
    void aMalformedExternalShaIsRefused() throws Exception {
        ledgerSetUp();

        Result result = close("T-A", "--sha", "xyz123", "--external-repo", "loudsight/ai-dev-kit", "--apply");

        assertEquals(2, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stderr().contains("7-40 lowercase hex"), result.stderr());
        assertTrue(rowLine(plan(), "T-A").contains("running"), plan());
        assertFalse(Files.exists(ledger));
    }

    @Test
    void anExternalRepoNeedsOwnerSlashNameAndASha() throws Exception {
        ledgerSetUp();

        assertEquals(2, close("T-A", "--sha", "1b80a155", "--external-repo", "no-slash").exit());
        assertEquals(2, close("T-A", "--external-repo", "loudsight/ai-dev-kit").exit());
    }

    @Test
    void reopenKeepsTheLandedLineAndAppendsAMarker() throws Exception {
        String sha = ledgerSetUp();
        String existing = HEADER + "2026-11-19\tT-A\t" + sha.substring(0, 8) + "\tobj-revenue,step-pay\n";
        commitLedger(existing);

        Result dry = close("T-A", "--status", "dropped", "--reopen", "--today", "2026-11-20");
        Result applied = close("T-A", "--status", "dropped", "--reopen", "--today", "2026-11-20", "--apply");

        assertEquals(0, dry.exit(), dry.stdout() + dry.stderr());
        assertTrue(dry.stdout().contains("the landed line stays"), dry.stdout());
        assertTrue(dry.stdout().contains("would add 2026-11-20\tT-A\t" + sha.substring(0, 8) + "\treopened"), dry.stdout());
        assertEquals(0, applied.exit(), applied.stdout() + applied.stderr());
        assertEquals(existing + "2026-11-20\tT-A\t" + sha.substring(0, 8) + "\treopened\n", Files.readString(ledger));
    }

    @Test
    void reopenOfARowAnEarlierCloseDeletedAppendsOnlyTheMarker() throws Exception {
        String sha = ledgerSetUp();
        close("T-A", "--sha", sha, "--today", "2026-11-19", "--force", "--apply", "--commit-kb");
        assertEquals("", rowLine(plan(), "T-A"), plan());
        String planBefore = plan();
        String ledgerBefore = Files.readString(ledger);

        Result result = close("T-A", "--status", "dropped", "--reopen", "--today", "2026-11-20", "--apply",
                "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertTrue(result.stdout().contains("row: T-A not in plan -> dropped"), result.stdout());
        assertEquals(ledgerBefore + "2026-11-20\tT-A\t" + sha.substring(0, 8) + "\treopened\n", Files.readString(ledger));
        assertEquals(planBefore, plan());
        assertEquals("plans/landed-ledger.tsv", git(kb, "show", "--name-only", "--format=", "HEAD"));
    }

    @Test
    void reopenOfAnEntryThatIsNeitherInThePlanNorTheLedgerIsRefused() throws Exception {
        ledgerSetUp();

        Result result = close("T-Z", "--status", "dropped", "--reopen", "--apply");

        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("no row T-Z"), result.stderr());
    }

    @Test
    void reopenNeedsStatusDropped() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--reopen");

        assertEquals(2, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("--reopen"), result.stderr());
    }

    @Test
    void aDroppedCloseWithoutReopenLeavesTheLedgerAlone() throws Exception {
        ledgerSetUp();

        Result result = close("T-A", "--status", "dropped", "--today", "2026-11-20", "--apply");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertFalse(Files.exists(ledger));
    }

    @Test
    void commitKbCommitsThePlanAndTheLedgerTogether() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertEquals(List.of("plans/coordinator-plan.md", "plans/landed-ledger.tsv"),
                git(kb, "show", "--name-only", "--format=", "HEAD").lines().sorted().toList());
        assertEquals("", git(kb, "status", "--porcelain"));
    }

    @Test
    void aLedgerChangedWhileClosingIsRefusedAndNothingWritten() throws Exception {
        String sha = ledgerSetUp();
        commitLedger(HEADER);
        String planBefore = plan();
        CoordCloseRow command = new CoordCloseRow();
        command.git = (dir, stdin, args) -> {
            if (args.contains("merge-base")) {
                try {
                    Files.writeString(ledger, HEADER + "2026-11-19\tT-Z\t12345678\t-\n");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return GitRunner.REAL.run(dir, stdin, args);
        };

        Result result = close(command, "T-A", "--sha", sha, "--today", "2026-11-20", "--apply");

        assertEquals(1, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("changed since it was read"), result.stderr());
        assertEquals(planBefore, plan());
    }

    @Test
    void aLandedCloseListsTheEntriesItUnblocks() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20");

        List<String> unblocked = result.stdout().lines().filter(line -> line.startsWith("unblocked: ")).toList();
        assertEquals(List.of("unblocked: T-B", "unblocked: T-E"), unblocked, result.stdout());
    }

    @Test
    void aForcedCloseThatDeletesTheRowStillListsTheEntriesItUnblocks() throws Exception {
        String sha = ledgerSetUp();

        Result result = close("T-A", "--sha", sha, "--today", "2026-11-20", "--force");

        List<String> unblocked = result.stdout().lines().filter(line -> line.startsWith("unblocked: ")).toList();
        assertEquals(List.of("unblocked: T-B", "unblocked: T-E"), unblocked, result.stdout());
        assertTrue(result.stdout().contains("row: T-A running -> deleted"), result.stdout());
    }

    @Test
    void jsonCarriesTheLedgerAndUnblocked() throws Exception {
        String sha = ledgerSetUp();

        Result result = Fixtures.runJson(new CoordCloseRow(), main, "T-A", "--sha", sha, "--today", "2026-11-20",
                "--plan", planFile.toString());

        assertEquals(0, result.exit(), result.stderr());
        JsonNode json = JsonMapper.builder().build().readTree(result.stdout());
        assertEquals("T-B", json.path("unblocked").path(0).asString(""));
        assertEquals("T-E", json.path("unblocked").path(1).asString(""));
        assertTrue(json.path("ledger").asString("").contains("would add"), json.toString());
    }
}
