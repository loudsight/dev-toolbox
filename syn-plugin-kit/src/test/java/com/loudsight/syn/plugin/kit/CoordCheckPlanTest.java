package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Synthetic plans only; the real kb/plans/coordinator-plan.md is never read here. */
class CoordCheckPlanTest {

    /** A git repo at {@code root} with one commit; returns that commit's sha. */
    private static String commitRepo(Path root) throws IOException {
        Fixtures.write(root.resolve("f.txt"), "x\n");
        git(root, "init", "-q");
        git(root, "add", "f.txt");
        git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "one");
        return Cmd.of("git", "-C", root.toString(), "rev-parse", "HEAD").capture().stdout().strip();
    }

    private static void git(Path root, String... args) {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-C", root.toString()));
        command.addAll(List.of(args));
        Cmd.of(command).discardErr().capture();
    }

    private static String fixture(String name, Path tree, String sha) throws IOException {
        try (InputStream in = Objects.requireNonNull(CoordCheckPlanTest.class.getResourceAsStream("/coord-check-plan/" + name), name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("@SHA@", sha).replace("@TREE@", tree.toString());
        }
    }

    /** Runs the command on fixture {@code name} inside a committed repo at {@code root}. */
    private static Result check(Path root, String name) throws Exception {
        String sha = commitRepo(root);
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture(name, root, sha));
        return Fixtures.run(new CoordCheckPlan(), root, plan.toString());
    }

    private static List<String> lines(Result result) {
        return result.stdout().lines().toList();
    }

    /** The output without the {@code finished-row} findings a landed row always has. */
    private static List<String> shaLines(Result result) {
        return lines(result).stream().filter(line -> !line.contains(": finished-row: ")).toList();
    }

    /** {@code plan} with the fixture's unlanded first row landed. */
    private static String landed(String plan) {
        return plan.replace("| done-unlanded 2026-11-15 |", "| landed 2026-11-15 |");
    }

    @Test
    void aCleanPlanHasNoFindings(@TempDir Path root) throws Exception {
        Result result = check(root, "clean.md");

        assertEquals("", result.stdout());
        assertEquals(0, result.exit(), result.stderr());
    }

    @Test
    void aPlanOverTheSizeLimitIsADefect(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        String big = fixture("clean.md", root, sha) + "\n" + "x".repeat(40_001) + "\n";
        Path plan = Fixtures.write(root.resolve("plan.md"), big);

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit());
        assertTrue(result.stdout().contains("plan-too-large"), result.stdout());
    }

    @Test
    void anUnknownStatusIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "unknown-status.md");

        assertEquals(1, result.exit());
        assertEquals(1, lines(result).size(), result.stdout());
        assertTrue(result.stdout().startsWith("line 16: bad-status:"), result.stdout());
        assertTrue(result.stdout().contains("queued"), result.stdout());
    }

    @Test
    void aLandedRowWithABadShaIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "bad-sha.md");

        assertEquals(1, result.exit());
        assertEquals(List.of("line 14: landed-sha-unknown: T-A deadbee"), shaLines(result));
    }

    @Test
    void aLandedRowWithAnExternalRepoShaHasNoShaFinding(@TempDir Path root) throws Exception {
        commitRepo(root);
        Path plan = Fixtures.write(root.resolve("plan.md"), landed(fixture("clean.md", root, "loudsight/ai-dev-kit@1b80a155")));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(List.of(), shaLines(result), result.stdout());
        assertEquals(1, lines(result).size(), result.stdout());
    }

    @Test
    void malformedUndatedAndTickedOpenItemsAreReported(@TempDir Path root) throws Exception {
        Result result = check(root, "bad-open-items.md");

        assertEquals(1, result.exit());
        List<String> found = lines(result);
        assertEquals(3, found.size(), result.stdout());
        assertTrue(found.get(0).startsWith("line 9: open-item-undated"), result.stdout());
        assertTrue(found.get(1).startsWith("line 10: open-item-malformed"), result.stdout());
        assertTrue(found.get(2).startsWith("line 11: open-item-ticked"), result.stdout());
    }

    @Test
    void aDuplicateRowIdIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "duplicate-id.md");

        assertEquals(1, result.exit());
        assertEquals(List.of("line 16: duplicate-id: T-A (first at line 14)"), lines(result));
    }

    @Test
    void aRunningRowWhoseTreeDoesNotExistIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "missing-tree.md");

        assertEquals(1, result.exit());
        assertEquals(List.of("line 15: running-tree-missing: T-B /no/such/coord-tree"), lines(result));
    }

    @Test
    void aHandoverInThePlanIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "handover-undated.md");

        assertEquals(1, result.exit());
        assertEquals(1, lines(result).size(), result.stdout());
        assertTrue(result.stdout().startsWith("line 5: handover-in-plan"), result.stdout());
    }

    @Test
    void aHandoverWithoutThePlansPriorityObjectiveIsReported(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        Path plan = Fixtures.write(root.resolve("plan.md"),
                "**PRIORITY OBJECTIVE (fixture):** finish the widget.\n\n" + fixture("clean.md", root, sha));

        assertEquals(0, Fixtures.run(new CoordCheckPlan(), root, plan.toString()).exit(), "no handover file");

        Path handover = Fixtures.write(root.resolve("coordinator-handover.md"),
                "**Handover 2026-11-20** (fixture)\n\nState.\n\n**Priority objective:** too far down.\n");
        Result omitted = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, omitted.exit());
        assertEquals(1, lines(omitted).size(), omitted.stdout());
        assertTrue(omitted.stdout().startsWith("line 1: priority-not-handed-over: "), omitted.stdout());

        Fixtures.write(handover, "**Handover 2026-11-20** (fixture)\n\n**Priority objective:** finish the widget.\n");
        Result carried = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(0, carried.exit(), carried.stdout() + carried.stderr());
    }

    @Test
    void conflictMarkersAreReported(@TempDir Path root) throws Exception {
        Result result = check(root, "conflict.md");

        assertEquals(1, result.exit());
        List<String> found = lines(result);
        assertEquals(3, found.size(), result.stdout());
        assertTrue(found.get(0).startsWith("line 4: conflict-marker"), result.stdout());
        assertTrue(found.get(1).startsWith("line 6: conflict-marker"), result.stdout());
        assertTrue(found.get(2).startsWith("line 7: conflict-marker"), result.stdout());
    }

    @Test
    void aRowWithTheWrongCellCountIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "bad-columns.md");

        assertEquals(1, result.exit());
        assertEquals(List.of("line 16: row-columns: T-C has 8 cells, header has 7"), lines(result));
    }

    @Test
    void aLandedShaNotOnOriginMasterIsReportedAndAPushedOneIsNot(@TempDir Path root) throws Exception {
        String pushed = commitRepo(root);
        git(root, "branch", "-M", "master");
        git(root, "init", "-q", "--bare", root.resolve("origin.git").toString());
        git(root, "remote", "add", "origin", root.resolve("origin.git").toString());
        git(root, "push", "-q", "origin", "master");
        Path plan = Fixtures.write(root.resolve("plan.md"), landed(fixture("clean.md", root, pushed)));
        assertEquals(List.of(), shaLines(Fixtures.run(new CoordCheckPlan(), root, plan.toString())));

        Fixtures.write(root.resolve("g.txt"), "y\n");
        git(root, "add", "g.txt");
        git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "two");
        String local = Cmd.of("git", "-C", root.toString(), "rev-parse", "HEAD").capture().stdout().strip();
        Fixtures.write(plan, landed(fixture("clean.md", root, local)));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit());
        assertEquals(List.of("line 14: landed-sha-unpushed: T-A " + local), shaLines(result));
    }

    @Test
    void withoutARepoTheShaCheckIsSkippedWithAWarning(@TempDir Path root) throws Exception {
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture("bad-sha.md", root, "unused"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(List.of(), shaLines(result), result.stdout());
        assertTrue(result.stderr().contains("warning: no git repo"), result.stderr());
    }

    @Test
    void theDefaultPlanIsKbPlansCoordinatorPlanUnderTheRepoRoot(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        Fixtures.write(root.resolve("kb/plans/coordinator-plan.md"), fixture("unknown-status.md", root, sha));

        Result result = Fixtures.run(new CoordCheckPlan(), root);

        assertEquals(1, result.exit());
        assertTrue(result.stdout().contains("bad-status"), result.stdout());
    }

    @Test
    void aMalformedCoordSettingIsAUsageErrorNamingTheKey(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.expedite.cap=two\n");

        Result result = check(root, "clean.md");

        assertEquals(2, result.exit());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().contains("coord.expedite.cap='two'"), result.stderr());
    }

    @Test
    void tagsAreCheckedAgainstTheRepoDocumentsAndWarningsGoToStderr(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/objectives-empty.md", root, ""));

        Result result = check(root, "clean.md");

        assertEquals(1, result.exit());
        assertEquals(List.of("untagged", "class-missing", "untagged", "class-missing", "untagged", "class-missing"),
                lines(result).stream().map(line -> line.split(": ", -1)[1]).toList(), result.stdout());
        assertTrue(lines(result).get(2).startsWith("line 15: untagged: T-B (running)"), result.stdout());
        assertTrue(result.stderr().contains("warning: line 0: roadmap-missing: kb/PROJECT_ROADMAP.md not found"),
                result.stderr());
        assertTrue(result.stderr().contains("warning: line 0: registry-empty"), result.stderr());
    }

    @Test
    void documentPathsComeFromSettingsAndTodayFromTheOption(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        Fixtures.write(root.resolve(".syn/config.properties"),
                "coord.objectives=docs/obj.md\ncoord.roadmap=docs/road.md\ncoord.fixed-date.buffer-days=2\n");
        Fixtures.write(root.resolve("docs/obj.md"), fixture("tags/objectives.md", root, sha));
        Fixtures.write(root.resolve("docs/road.md"), fixture("tags/roadmap.md", root, sha));
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture("clean.md", root, sha).replace(
                "| T-C | goal c with `a|b` code | - | ready | - | mvn | dispatch |",
                "| T-C | goal c with `a|b` code | - | ready | - | mvn | dispatch | obj-infra | fixed-date due 2026-11-24 est 3d |")
                .replace("| next action |", "| next action | serves | class |").replace("|---|---|---|---|---|---|---|",
                        "|---|---|---|---|---|---|---|---|---|")
                .replace("| mvn | none |", "| mvn | none | none | ops |")
                .replace("| T-B | goal b | " + root + " | running | - | mvn | wait |",
                        "| T-B | goal b | " + root + " | running | - | mvn | wait | none | ops |"));

        Result early = Fixtures.run(new CoordCheckPlan(), root, plan.toString(), "--today", "2026-11-19");
        Result late = Fixtures.run(new CoordCheckPlan(), root, plan.toString(), "--today", "2026-11-20");

        assertEquals("", early.stdout(), early.stderr());
        assertEquals(0, early.exit());
        assertEquals(1, late.exit());
        assertEquals(List.of("line 16: fixed-date-late-start: T-C is ready but had to start by 2026-11-19 (due "
                + "2026-11-24 less est and buffer); dispatch it now or renegotiate the date"), lines(late));
    }

    @Test
    void anIdCommittedAtHeadAndRemovedSinceIsReported(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/objectives.md", root, sha));
        git(root, "add", "kb/PROJECT_OBJECTIVES.md");
        git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "ids");
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/objectives-removed.md", root, sha));
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture("handover-undated.md", root, sha));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertTrue(result.stdout().contains("line 0: objective-id-removed: kb/PROJECT_OBJECTIVES.md obj-old was declared"),
                result.stdout());
    }

    @Test
    void aMissingPlanFileIsAUsageError(@TempDir Path root) throws Exception {
        Result result = Fixtures.run(new CoordCheckPlan(), root, root.resolve("absent.md").toString());

        assertEquals(2, result.exit());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().contains("absent.md"), result.stderr());
    }

    private static final String REASON_NONE_DEFECT = "reviewer-reason-missing: T-A says 'reviewer: none' with no reason "
            + "in its next action: write reviewer: none (<one-line reason>)";

    private static final String GUARD_HEAD = """
            # Coordinator task table

            ## Open items
            @ITEMS@

            | id | goal | tree | status | sha | verify | next action | blocked-by |
            |---|---|---|---|---|---|---|---|
            """;

    private static final String POINTER_HEAD = """
            # Coordinator task table

            ## Open items
            - [ ] item (src; 2026-11-25)

            | id | status | sha | entry |
            |---|---|---|---|
            """;

    /** The reason-field rule is off by default; these tests switch it on for the field {@code reviewer}. */
    private static void reasonFieldOn(Path root) throws IOException {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.reason-field=reviewer\n");
    }

    private static Path guardPlan(Path root, String items, String... rows) throws IOException {
        reasonFieldOn(root);
        return Fixtures.write(root.resolve("plan.md"),
                GUARD_HEAD.replace("@ITEMS@", items) + String.join("", rows));
    }

    private static String guardRow(String id, String status, String blockedBy) {
        return guardRow(id, status, "go", blockedBy);
    }

    private static String guardRow(String id, String status, String nextAction, String blockedBy) {
        return "| " + id + " | goal | - | " + status + " | - | mvn | " + nextAction
                + " | " + blockedBy + " |\n";
    }

    private static Path pointerPlan(Path root, String status, String entry) throws IOException {
        reasonFieldOn(root);
        Fixtures.write(root.resolve("entries/T-A.md"), entry);
        return Fixtures.write(root.resolve("plan.md"),
                POINTER_HEAD + "| T-A | " + status + " | - | entries/T-A.md |\n");
    }

    private static String entry(String goal, String nextAction) {
        return "# T-A\n\n## Goal\n\n" + goal + "\n\n## Verify\n\nv\n\n## Next action\n\n" + nextAction
                + "\n\n## Why\n\n-\n";
    }

    private static Result legacyAction(Path root, String nextAction) throws Exception {
        Path plan = guardPlan(root, "- [ ] item (src; 2026-11-25)", guardRow("T-A", "ready", nextAction, "-"));
        return Fixtures.run(new CoordCheckPlan(), root, plan.toString());
    }

    private static Result pointerAction(Path root, String nextAction) throws Exception {
        Path plan = pointerPlan(root, "ready", entry("-", nextAction));
        return Fixtures.run(new CoordCheckPlan(), root, plan.toString());
    }

    @Test
    void aDependencyInNeitherPlanNorLedgerIsADefect(@TempDir Path root) throws Exception {
        Path plan = guardPlan(root, "- [ ] item (src; 2026-11-25)", guardRow("T-A", "ready", "T-GONE"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("dangling-dependency: T-A depends on T-GONE"), result.stdout());
    }

    @Test
    void aDependencyTheLedgerKnowsIsNotDangling(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"),
                "date\tentry\tsha\tserves\n2026-11-18\tT-GONE\taaaaaaaa\t-\n");
        Path plan = guardPlan(root, "- [ ] item (src; 2026-11-25)", guardRow("T-A", "ready", "T-GONE; T-B"),
                guardRow("T-B", "ready", "-"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals("", result.stdout());
        assertEquals(0, result.exit(), result.stderr());
    }

    @Test
    void anOpenItemOverThreeHundredBytesIsAWarning(@TempDir Path root) throws Exception {
        String longItem = "- [ ] " + "x".repeat(300) + " (src; 2026-11-25)";
        Path plan = guardPlan(root, longItem + "\n- [ ] short (src; 2026-11-25)", guardRow("T-A", "ready", "-"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(0, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("warning: line 4: item-too-long"), result.stderr());
        assertFalse(result.stderr().contains("line 5: item-too-long"), result.stderr());
    }

    @Test
    void anOwnerOrUnprovenItemNamingAnAbsentRowIsFlagged(@TempDir Path root) throws Exception {
        Path plan = guardPlan(root,
                """
                - [ ] T-GONE: OWNER: decide the thing (src; 2026-11-25)
                - [ ] T-GONE: fine (src; 2026-11-25)
                - [ ] T-A: unproven on a real host (src; 2026-11-25)""",
                guardRow("T-A", "ready", "-"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(0, result.exit(), result.stdout());
        String all = result.stdout() + result.stderr();
        assertTrue(all.contains("line 4: archived-with-open-claim: T-GONE"), all);
        assertFalse(all.contains("line 5: archived-with-open-claim"), all);
        assertFalse(all.contains("line 6: archived-with-open-claim"), all);
    }

    @Test
    void aLandedOrDroppedRowStillInTheTableIsADefect(@TempDir Path root) throws Exception {
        String sha = commitRepo(root);
        Path plan = guardPlan(root, "- [ ] item (src; 2026-11-25)",
                "| T-A | goal | - | landed 2026-11-27 | `" + sha + "` | mvn | go | - |\n",
                guardRow("T-B", "dropped", "-"), guardRow("T-C", "ready", "-"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(2, lines(result).size(), result.stdout());
        assertTrue(lines(result).get(0).startsWith("line 8: finished-row: T-A is landed"), result.stdout());
        assertTrue(lines(result).get(1).startsWith("line 9: finished-row: T-B is dropped"), result.stdout());
        assertTrue(result.stdout().contains("coord-close-row T-B --status dropped"), result.stdout());
    }

    @Test
    void aTickedOpenItemIsADefectOnItsOwn(@TempDir Path root) throws Exception {
        Path plan = guardPlan(root, "- [x] done (src; 2026-11-25)", guardRow("T-A", "ready", "-"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(1, lines(result).size(), result.stdout());
        assertTrue(lines(result).get(0).startsWith("line 4: open-item-ticked"), result.stdout());
    }

    @Test
    void aPointerTableWithNoTreeColumnIsCleanEvenWithARunningRow(@TempDir Path root) throws Exception {
        String entry = "# E\n\n## Goal\n\ng\n\n## Verify\n\nv\n\n## Next action\n\nn\n";
        Fixtures.write(root.resolve("entries/T-A.md"), entry);
        Fixtures.write(root.resolve("entries/T-B.md"), entry);
        Fixtures.write(root.resolve("entries/T-C.md"), entry);
        Result result = check(root, "pointer.md");

        assertEquals("", result.stdout());
        assertEquals(0, result.exit(), result.stderr());
    }

    @Test
    void aPointerTableMissingARequiredColumnOrCellIsReported(@TempDir Path root) throws Exception {
        Result result = check(root, "pointer-bad-header.md");

        assertEquals(1, result.exit(), result.stderr());
        assertTrue(lines(result).contains("line 6: table-column-missing: sha"), result.stdout());
        assertFalse(result.stdout().contains("table-column-missing: tree"), result.stdout());
        assertTrue(result.stdout().contains("line 9: row-columns: T-B has 3 cells, header has 4"), result.stdout());
    }

    @Test
    void aReadyLegacyRowWithBareReasonNoneIsRefused(@TempDir Path root) throws Exception {
        Result result = legacyAction(root, "reviewer: none");

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), result.stdout());
    }

    @Test
    void aReadyPointerRowWithBareReasonNoneIsRefused(@TempDir Path root) throws Exception {
        Result result = pointerAction(root, "reviewer: none");

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), result.stdout());
    }

    @Test
    void aPointerRowWithBareReasonNoneInBothPlacesIsReportedOnce(@TempDir Path root) throws Exception {
        reasonFieldOn(root);
        Fixtures.write(root.resolve("entries/T-A.md"), entry("-", "reviewer: none"));
        Path plan = Fixtures.write(root.resolve("plan.md"), POINTER_HEAD
                .replace("| id | status | sha | entry |", "| id | status | sha | entry | next action |")
                .replace("|---|---|---|---|", "|---|---|---|---|---|")
                + "| T-A | ready | - | entries/T-A.md | reviewer: none |\n");

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), result.stdout());
    }

    @Test
    void aReadyRowWithAReasonNoneReasonPassesInBothTableShapes(@TempDir Path root) throws Exception {
        Result legacy = legacyAction(root, "reviewer: none (sign-in and secrets)");
        Result pointer = pointerAction(root, "reviewer: none (sign-in and secrets)");

        assertEquals("", legacy.stdout());
        assertEquals(0, legacy.exit(), legacy.stderr());
        assertEquals("", pointer.stdout());
        assertEquals(0, pointer.exit(), pointer.stderr());
    }

    @Test
    void aReadyRowWithNoReasonFieldPasses(@TempDir Path root) throws Exception {
        Result legacy = legacyAction(root, "dispatch");
        Result pointer = pointerAction(root, "dispatch");

        assertEquals("", legacy.stdout());
        assertEquals(0, legacy.exit(), legacy.stderr());
        assertEquals("", pointer.stdout());
        assertEquals(0, pointer.exit(), pointer.stderr());
    }

    @Test
    void aBlockedRowWithBareReasonNonePassesInBothTableShapes(@TempDir Path root) throws Exception {
        Path legacyPlan = guardPlan(root, "- [ ] item (src; 2026-11-25)",
                guardRow("T-A", "blocked", "reviewer: none", "-"));
        Result legacy = Fixtures.run(new CoordCheckPlan(), root, legacyPlan.toString());
        Path pointerFile = pointerPlan(root, "blocked", entry("-", "reviewer: none"));
        Result pointer = Fixtures.run(new CoordCheckPlan(), root, pointerFile.toString());

        assertEquals("", legacy.stdout());
        assertEquals(0, legacy.exit(), legacy.stderr());
        assertEquals("", pointer.stdout());
        assertEquals(0, pointer.exit(), pointer.stderr());
    }

    @Test
    void bareReasonNoneInTheGoalSectionOnlyPasses(@TempDir Path root) throws Exception {
        Path plan = pointerPlan(root, "ready", entry("reviewer: none", "wait"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals("", result.stdout());
        assertEquals(0, result.exit(), result.stderr());
    }

    @Test
    void reasonNoneSpellingsAreJudgedInALegacyNextAction(@TempDir Path root) throws Exception {
        for (String action : List.of(
                "reviewer: none (sign-in and secrets)",
                "reviewer: none (security: includes the /admin change). More text",
                "reviewer: none (security (admin) path)",
                "`reviewer: none` (deploy)",
                "Reviewer: NONE (sign-in and secrets)",
                "reviewer: read",
                "reviewer: edit",
                "reviewer: nonexistent",
                "reviewer: none\\|read\\|edit",
                "`reviewer: none|read|edit`")) {
            Result result = legacyAction(root, action);

            assertEquals("", result.stdout(), action);
            assertEquals(0, result.exit(), action + ": " + result.stderr());
        }
        for (String action : List.of(
                "reviewer: none",
                "reviewer: none.",
                "reviewer: none. Evidence: x",
                "reviewer: none ()",
                "reviewer: none ( )",
                "Reviewer: NONE")) {
            Result result = legacyAction(root, action);

            assertEquals(1, result.exit(), action);
            assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), action + ": " + result.stdout());
        }
    }

    @Test
    void reasonNoneMultilineSpellingsAreJudgedInAPointerNextAction(@TempDir Path root) throws Exception {
        Result wrapped = pointerAction(root, "reviewer: none (security and trust-boundary\ndesign)");
        Result split = pointerAction(root, "reviewer: none\n(reason)");
        Result template = pointerAction(root, "reviewer: none|read|edit");

        assertEquals("", wrapped.stdout());
        assertEquals(0, wrapped.exit(), wrapped.stderr());
        assertEquals(1, split.exit(), split.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(split), split.stdout());
        assertEquals("", template.stdout());
        assertEquals(0, template.exit(), template.stderr());
    }

    @Test
    void aPointerNextActionHeadingIsMatchedIgnoringCase(@TempDir Path root) throws Exception {
        String lowercase = entry("-", "reviewer: none").replace("## Next action", "## next action");
        Path plan = pointerPlan(root, "ready", lowercase);

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), result.stdout());
    }

    @Test
    void aRowWithAnyBareReasonNoneIsReportedOnce(@TempDir Path root) throws Exception {
        Result result = legacyAction(root, "reviewer: none (deploy). Then reviewer: none");

        assertEquals(1, result.exit(), result.stderr());
        assertEquals(List.of("line 8: " + REASON_NONE_DEFECT), lines(result), result.stdout());
    }

    @Test
    void withoutTheReasonFieldSettingABareReasonNoneIsNotADefect(@TempDir Path root) throws Exception {
        Path plan = guardPlan(root, "- [ ] item (src; 2026-11-25)", guardRow("T-A", "ready", "reviewer: none", "-"));
        Files.delete(root.resolve(".syn/config.properties"));

        Result result = Fixtures.run(new CoordCheckPlan(), root, plan.toString());

        assertEquals("", result.stdout());
        assertEquals(0, result.exit(), result.stderr());
    }
}
