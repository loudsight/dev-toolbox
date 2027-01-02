package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.coord.CoordPlan;
import com.loudsight.syn.core.coord.BacklogCap;
import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.core.coord.GitRunner;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synthetic plans and objective documents only; the real kb/plans/coordinator-plan.md is never read here. */
class CoordAddEntryTest {

    private static final String TODAY = "2026-11-20";
private static final String NEW_ROW = "| T-NEW | ready | enabler | obj-revenue | mod-a, kb, host:dev | - | - | "
        + "[handed-over] fix a \\| b | entries/T-NEW.md |";
private static final String PARKED = "- [ ] PARKED T-NEW: fix it, names no class "
            + "(source: coord-add-entry; 2026-11-20)";

    private static String fixture(String name) throws IOException {
        try (InputStream in = Objects.requireNonNull(CoordAddEntryTest.class.getResourceAsStream("/coord-check-plan/" + name), name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The plan at {@code root}/plan.md, the registry fixtures at their default paths and a module {@code mod-a}. */
    private static Path setUp(Path root, String planFixture) throws IOException {
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/objectives.md"));
        Fixtures.write(root.resolve("kb/PROJECT_ROADMAP.md"), fixture("tags/roadmap.md"));
        Files.createDirectories(root.resolve("mod-a"));
        return Fixtures.entries(Fixtures.write(root.resolve("plan.md"), fixture(planFixture)));
    }

    private static Path setUp(Path root) throws IOException {
        return setUp(root, "tags/plan-add-entry.md");
    }

    private static List<String> args(Path plan, String... extra) {
        List<String> args = new ArrayList<>(List.of("T-NEW", "--goal", "[handed-over] fix a | b", "--verify", "mvn", "--modules",
                "mod-a, kb, host:dev", "--plan", plan.toString(), "--today", TODAY));
        args.addAll(List.of(extra));
        return args;
    }

    private static List<String> tagged(Path plan, String... extra) {
        List<String> args = args(plan, "--class", "enabler", "--serves", "obj-revenue", "--why", "owner 2026-11-20");
        args.addAll(List.of(extra));
        return args;
    }

    private static Result add(CoordAddEntry command, Path root, List<String> args) throws Exception {
        return Fixtures.run(command, root, args.toArray(String[]::new));
    }

    private static Result add(Path root, List<String> args) throws Exception {
        return add(new CoordAddEntry(), root, args);
    }

    private static List<String> parkArgs(Path plan, String... extra) {
        List<String> args = new ArrayList<>(List.of("T-NEW", "--goal", "fix it", "--verify", "mvn", "--modules", "-",
                "--plan", plan.toString(), "--today", TODAY, "--serves", "obj-revenue"));
        args.addAll(List.of(extra));
        return args;
    }

    private static Result check(Path root, Path plan) throws Exception {
        return Fixtures.run(new CoordCheckPlan(), root, plan.toString(), "--today", TODAY);
    }

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.name=t", "-c", "user.email=t@t"));
        command.addAll(List.of(args));
        return Cmd.of(command).discardErr().capture().stdout().strip();
    }

    /** The identity is set in the repo because the command under test commits with plain git. */
    private static void initKb(Path kb) {
        git(kb, "init", "-q", "-b", "master");
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
    }

    /** The plan fixture committed in a kb git repo at {@code root}/kbrepo. */
    private static Path committedPlan(Path root) throws IOException {
        setUp(root);
        Path kb = root.resolve("kbrepo");
        Path plan = Fixtures.write(kb.resolve("plans/coordinator-plan.md"), fixture("tags/plan-add-entry.md"));
        initKb(kb);
        git(kb, "add", "plans/coordinator-plan.md");
        git(kb, "commit", "-q", "-m", "plan");
        return plan;
    }

    private static String text(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    void theCoordPlanSettingNamesThePlanAndAMalformedSettingIsUsage(@TempDir Path root) throws Exception {
        setUp(root);
        Path plan = Fixtures.write(root.resolve("work/queue.md"), fixture("tags/plan-add-entry.md"));
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.plan=work/queue.md\n");

        Result result = add(root, List.of("T-NEW", "--goal", "[handed-over] fix a | b", "--verify", "mvn", "--modules",
                "mod-a, kb, host:dev", "--class", "enabler", "--serves", "obj-revenue", "--why", "owner 2026-11-20",
                "--today", TODAY, "--apply"));

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(text(plan).contains(NEW_ROW), text(plan));

        Fixtures.write(root.resolve(".syn/config.properties"), "coord.dispatch.max=lots\n");
        Result malformed = add(root, args(plan, "--class", "enabler"));

        assertEquals(2, malformed.exit(), malformed.stderr());
        assertTrue(malformed.stderr().contains("malformed setting"), malformed.stderr());
    }

    private static void cap(Path root, int cap) throws IOException {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.backlog.cap=" + cap + "\n");
    }

    @Test
    void anAddOrAParkedItemOverTheBacklogCapWritesNothing(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        String before = text(plan);
        int entries = BacklogCap.count(CoordPlan.parse(before));
        cap(root, entries);
        Fixtures.write(root.resolve("backlog-cap.tsv"), "date\tcount\n2026-11-01\t0\n");

        for (List<String> args : List.of(tagged(plan, "--apply"), parkArgs(plan, "--apply"))) {
            Result result = add(root, args);

            assertEquals(4, result.exit(), result.stdout());
            assertTrue(result.stderr().contains("close or merge an item first"), result.stderr());
        }
        assertEquals(before, text(plan));
        assertFalse(Files.exists(root.resolve("coordinator-backlog.md")));
        assertFalse(Files.exists(root.resolve("entries/T-NEW.md")));
    }

    @Test
    void anAddThatReachesTheBacklogCapIsAllowedAndRecordsIt(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        cap(root, BacklogCap.count(CoordPlan.parse(text(plan))) + 1);

        Result result = add(root, tagged(plan, "--apply"));

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(Files.exists(root.resolve("backlog-cap.tsv")));
    }

    @Test
    void noClassDryRunShowsTheParkedOpenItemAndExitsFour(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        byte[] before = Files.readAllBytes(plan);

        Result result = add(root, parkArgs(plan));

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("open item: " + PARKED), result.stdout());
        assertTrue(result.stdout().contains("+" + PARKED), result.stdout());
        assertTrue(result.stdout().contains("(dry run)"), result.stdout());
        assertTrue(result.stderr().contains("names no class"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(plan));
        assertFalse(Files.exists(root.resolve("coordinator-backlog.md")));
    }

    @Test
    void noClassUnderApplyWritesOnlyTheBacklogOpenItemAndNoNewLintFindings(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        String before = text(plan);
        Result lintBefore = check(root, plan);

        Result result = add(root, parkArgs(plan, "--apply"));

        assertEquals(4, result.exit(), result.stderr());
        assertEquals(before, text(plan));
        String backlog = text(root.resolve("coordinator-backlog.md"));
        assertTrue(backlog.endsWith("## Open items\n" + PARKED + "\n"), backlog);
        Result lintAfter = check(root, plan);
        assertEquals(lintBefore.exit(), lintAfter.exit(), lintAfter.stdout());
        assertEquals(lintBefore.stdout(), lintAfter.stdout());
    }

    @Test
    void noServesIsRefusedListingTheValidIdsAndWritesNothing(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        byte[] before = Files.readAllBytes(plan);

        for (List<String> extra : List.of(List.<String>of(), List.of("--class", "ops"))) {
            List<String> args = new ArrayList<>(List.of("T-NEW", "--goal", "fix it", "--verify", "mvn", "--modules", "-",
                    "--plan", plan.toString(), "--today", TODAY, "--apply"));
            args.addAll(extra);
            Result result = add(root, args);

            assertEquals(4, result.exit(), result.stderr());
            assertTrue(result.stderr().contains("REFUSED") && result.stderr().contains("names no --serves"),
                    result.stderr());
            assertTrue(result.stderr().contains("obj-revenue"), result.stderr());
            assertArrayEquals(before, Files.readAllBytes(plan));
            assertFalse(Files.exists(root.resolve("coordinator-backlog.md")));
        }
    }

    @Test
    void anUnknownClassExitsTwoListingTheAllowedValues(@TempDir Path root) throws Exception {
        Path plan = setUp(root);

        Result result = add(root, args(plan, "--class", "bogus", "--serves", "none"));

        assertEquals(2, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("enabler, expedite, fixed-date, owner-utility, ops, tooling"),
                result.stderr());
    }

    @Test
    void launchAndOutcomeAreNotClasses(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        byte[] before = Files.readAllBytes(plan);

        for (String word : List.of("launch", "outcome")) {
            Result result = add(root, args(plan, "--class", word, "--serves", "none", "--apply"));
            assertEquals(2, result.exit(), word + ": " + result.stderr());
            assertTrue(result.stderr().contains("--class '" + word + "'"), result.stderr());
        }
        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void fixedDateNeedsDueAndEstimate(@TempDir Path root) throws Exception {
        Path plan = setUp(root);

        Result noDue = add(root, args(plan, "--class", "fixed-date", "--serves", "none", "--estimate", "3d"));
        Result noEstimate = add(root, args(plan, "--class", "fixed-date", "--serves", "none", "--due", "2026-12-31"));
        Result dueOnOps = add(root, args(plan, "--class", "ops", "--serves", "none", "--due", "2026-12-31"));

        assertEquals(2, noDue.exit(), noDue.stderr());
        assertTrue(noDue.stderr().contains("--due YYYY-MM-DD and --estimate Nd"), noDue.stderr());
        assertEquals(2, noEstimate.exit(), noEstimate.stderr());
        assertEquals(2, dueOnOps.exit(), dueOnOps.stderr());
    }

    @Test
    void aFixedDateDueInThePastIsRefusedAFutureOneAdded(@TempDir Path root) throws Exception {
        Path plan = setUp(root);

        Result past = add(root, args(plan, "--class", "fixed-date", "--serves", "obj-infra", "--due", "2026-11-19",
                "--estimate", "2d"));
        Result future = add(root, args(plan, "--class", "fixed-date", "--serves", "obj-infra", "--due", "2026-12-31",
                "--estimate", "2d"));

        assertEquals(4, past.exit(), past.stderr());
        assertTrue(past.stderr().contains("--due 2026-11-19 is before today"), past.stderr());
        assertEquals(0, future.exit(), future.stderr());
        assertTrue(future.stdout().contains("| fixed-date due 2026-12-31 est 2d |"), future.stdout());
    }

    @Test
    void aRowNeitherHandedOverNorWaitingOnTheOwnerIsRefusedAndWritesNothing(@TempDir Path root) throws Exception {
        Path plan = pointerSetUp(root);
        byte[] before = Files.readAllBytes(plan);
        for (String goal : List.of("fix it", "quote `[handed-over]` only", "[owner] fix it",
                "a".repeat(60) + " [handed-over]")) {
            List<String> args = tagged(plan, "--apply");
            args.set(args.indexOf("[handed-over] fix a | b"), goal);

            Result result = add(root, args);

            assertEquals(4, result.exit(), goal + " " + result.stdout());
            assertTrue(result.stderr().contains("start --goal with [handed-over]"), result.stderr());
            assertArrayEquals(before, Files.readAllBytes(plan));
            assertFalse(Files.exists(root.resolve("entries/T-NEW.md")), goal);
        }
    }

    @Test
    void aRowBlockedByTheOwnerNeedsNoHandOverMark(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        List<String> args = tagged(plan, "--blocked-by", "owner: pick one", "--apply");
        args.set(args.indexOf("[handed-over] fix a | b"), "fix it");

        Result result = add(root, args);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(text(plan).contains("| fix it | entries/T-NEW.md |"), text(plan));
    }

    @Test
    void aRowThatARowOfThePlanIsBlockedByNeedsNoHandOverMark(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        String waiting = "| T-W | blocked | tooling | none | - | T-NEW | - | wait | entries/T-W.md |";
        List<String> lines = new ArrayList<>(text(plan).lines().toList());
        lines.add(14, waiting);
        Files.writeString(plan, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        Fixtures.entries(plan);
        List<String> args = tagged(plan, "--apply");
        args.set(args.indexOf("[handed-over] fix a | b"), "fix it");

        Result result = add(root, args);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(text(plan).contains("| fix it | entries/T-NEW.md |"), text(plan));
    }

    @Test
    void aDuplicateIdLeavesTheBytesUnchanged(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        byte[] before = Files.readAllBytes(plan);
        List<String> args = tagged(plan, "--apply");
        args.set(0, "T-L");

        Result result = add(root, args);

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("T-L is already an entry"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void anUnresolvedServesIdIsRefused(@TempDir Path root) throws Exception {
        Path plan = setUp(root);

        Result result = add(root, args(plan, "--class", "ops", "--serves", "obj-nope"));

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("serves obj-nope, which no objectives/roadmap id line declares"),
                result.stderr());
    }

    @Test
    void withAnEmptyRegistryAServesIdIsAcceptedWithAWarning(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("mod-a"));
        Path plan = Fixtures.write(root.resolve("plan.md"), fixture("tags/plan-add-entry.md"));

        Result result = add(root, args(plan, "--class", "ops", "--serves", "obj-nope"));

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("warning: the objectives and roadmap documents declare no ids yet"),
                result.stderr());
    }

    @Test
    void anEnablerWithoutACheckableWhyIsRefused(@TempDir Path root) throws Exception {
        Path plan = setUp(root);

        Result none = add(root, args(plan, "--class", "enabler", "--serves", "obj-revenue"));
        Result vague = add(root, args(plan, "--class", "expedite", "--serves", "obj-revenue", "--why", "seems urgent"));
        Result cited = add(root, args(plan, "--class", "expedite", "--serves", "obj-revenue", "--why", "after T-L"));

        assertEquals(4, none.exit(), none.stderr());
        assertTrue(none.stderr().contains("T-NEW is enabler; give --why"), none.stderr());
        assertEquals(4, vague.exit(), vague.stderr());
        assertEquals(0, cited.exit(), cited.stderr());
    }

    @Test
    void aModulePathNotInTheRepoIsRefused(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        List<String> args = args(plan, "--class", "ops", "--serves", "none");
        args.set(args.indexOf("mod-a, kb, host:dev"), "mod-a, mod-gone");

        Result result = add(root, args);

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("no such module path in the repo: mod-gone"), result.stderr());
    }

    @Test
    void aHeaderWithoutTheTagColumnsIsRefusedWithTheMigration(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "tags/plan-add-entry-old-header.md");
        byte[] before = Files.readAllBytes(plan);

        Result result = add(root, tagged(plan, "--apply"));

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("lacks serves, class, modules, blocked-by"), result.stderr());
        assertTrue(result.stderr().contains("migrates the header"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void aDirtyPlanIsRefusedUnderApplyButADryRunProceeds(@TempDir Path root) throws Exception {
        Path plan = committedPlan(root);
        Files.writeString(plan, "\n<!-- local edit -->\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(plan);

        Result applied = add(root, tagged(plan, "--apply"));
        Result dry = add(root, tagged(plan));

        assertEquals(4, applied.exit(), applied.stderr());
        assertTrue(applied.stderr().contains("has uncommitted changes in kb"), applied.stderr());
        assertEquals(0, dry.exit(), dry.stderr());
        assertTrue(dry.stderr().contains("--apply would refuse"), dry.stderr());
        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void aPlanChangedBetweenReadAndWriteIsRefused(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        String concurrent = text(plan) + "concurrent edit\n";
        CoordAddEntry command = new CoordAddEntry();
        command.beforeWrite = () -> {
            try {
                Files.writeString(plan, concurrent, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };

        Result result = add(command, root, tagged(plan, "--apply"));

        assertEquals(4, result.exit(), result.stderr());
        assertTrue(result.stderr().contains("changed since it was read"), result.stderr());
        assertEquals(concurrent, text(plan));
    }

    @Test
    void aDryRunPrintsTheRowAndDiffAndWritesNothing(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        byte[] before = Files.readAllBytes(plan);

        Result result = add(root, tagged(plan));

        assertEquals(0, result.exit(), result.stderr());
        List<String> lines = result.stdout().lines().toList();
        assertTrue(lines.contains("entry: T-NEW added at line 15 (dry run)"), result.stdout());
        assertTrue(lines.contains("row: " + NEW_ROW), result.stdout());
        assertTrue(lines.contains("@@ -14,0 +15 @@"), result.stdout());
        assertTrue(lines.contains("+" + NEW_ROW), result.stdout());
        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void applyAddsExactlyOneEscapedRowThatTheOtherCommandsRead(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        String before = text(plan);
        Result lintBefore = check(root, plan);

        Result result = add(root, tagged(plan, "--apply"));

        assertEquals(0, result.exit(), result.stderr());
        List<String> lines = new ArrayList<>(before.lines().toList());
        lines.add(14, NEW_ROW);
        assertEquals(String.join("\n", lines) + "\n", text(plan));
        Result lintAfter = check(root, plan);
        assertEquals(lintBefore.stdout(), lintAfter.stdout());
        assertFalse(lintAfter.stderr().contains("T-NEW"), lintAfter.stderr());
        Result shown = Fixtures.run(new CoordGetEntry(), root, "T-NEW", "--plan", plan.toString(), "--today", TODAY);
        assertEquals(0, shown.exit(), shown.stderr());
        assertTrue(shown.stdout().lines().toList().contains("line: 15"), shown.stdout());
        assertTrue(shown.stdout().lines().toList().contains("class: enabler"), shown.stdout());
        assertTrue(shown.stdout().lines().toList().contains("findings: none"), shown.stdout());
    }

    @Test
    void jsonCarriesTheOutcome(@TempDir Path root) throws Exception {
        Path plan = setUp(root);
        JsonMapper mapper = JsonMapper.builder().build();

        Result added = Fixtures.runJson(new CoordAddEntry(), root, tagged(plan).toArray(String[]::new));
        Result parked = Fixtures.runJson(new CoordAddEntry(), root, parkArgs(plan).toArray(String[]::new));
        List<String> duplicate = tagged(plan);
        duplicate.set(0, "T-L");
        Result refused = Fixtures.runJson(new CoordAddEntry(), root, duplicate.toArray(String[]::new));

        JsonNode json = mapper.readTree(added.stdout());
        assertEquals("added", json.path("outcome").asString(""));
        assertEquals("T-NEW", json.path("id").asString(""));
        assertEquals(15, json.path("line").asInt(0));
        assertEquals(NEW_ROW, json.path("row").asString(""));
        assertEquals("", json.path("openItem").asString("x"));
        assertTrue(json.path("diff").asString("").contains("+" + NEW_ROW), json.toString());
        assertFalse(json.path("applied").asBoolean(true));
        assertEquals("not requested", json.path("kb").asString(""));
        JsonNode park = mapper.readTree(parked.stdout());
        assertEquals("parked", park.path("outcome").asString(""));
        assertEquals(PARKED, park.path("openItem").asString(""));
        assertEquals(7, park.path("line").asInt(0));
        assertTrue(park.path("file").asString("").endsWith("coordinator-backlog.md"), park.toString());
        JsonNode refusal = mapper.readTree(refused.stdout());
        assertEquals("refused", refusal.path("outcome").asString(""));
        assertEquals(4, refused.exit());
    }

    private static String validEntry(String id) {
        return "# " + id + "\n\n## Goal\n\ng\n\n## Verify\n\nv\n\n## Next action\n\nn\n\n## Why\n\n-\n";
    }

    /** A pointer plan at {@code root}/plan.md with a valid entry file for its one row. */
    private static Path pointerSetUp(Path root) throws IOException {
        Path plan = setUp(root, "tags/plan-add-pointer.md");
        Fixtures.write(root.resolve("entries/T-L.md"), validEntry("T-L"));
        return plan;
    }

    @Test
    void aPointerTableGetsAPointerRowAndAnEntryFile(@TempDir Path root) throws Exception {
        Path plan = pointerSetUp(root);
        Path entry = root.resolve("entries/T-NEW.md");
        String before = text(plan);

        Result dry = add(root, tagged(plan, "--next-action", "dispatch it"));
        assertEquals(0, dry.exit(), dry.stderr());
        assertTrue(dry.stdout().contains("entry file: " + entry), dry.stdout());
        assertEquals(before, text(plan));
        assertFalse(Files.exists(entry));

        Result applied = add(root, tagged(plan, "--next-action", "dispatch it", "--apply"));

        assertEquals(0, applied.exit(), applied.stderr());
        assertTrue(text(plan).lines().toList().contains(NEW_ROW), text(plan));
        assertEquals("""
                # T-NEW

                ## Goal

                [handed-over] fix a | b

                ## Verify

                mvn

                ## Next action

                dispatch it

                ## Why

                owner 2026-11-20
                """, text(entry));
        Result lint = check(root, plan);
        assertEquals(0, lint.exit(), lint.stdout() + lint.stderr());
        Result shown = Fixtures.run(new CoordGetEntry(), root, "T-NEW", "--plan", plan.toString(), "--today", TODAY);
        assertEquals(0, shown.exit(), shown.stderr());
        assertTrue(shown.stdout().contains("## Verify"), shown.stdout());
    }

    @Test
    void aPointerRowTitleIsTheFirst60CharsOfTheGoalAndTheEntryFileKeepsTheFullGoal(@TempDir Path root)
            throws Exception {
        Path plan = pointerSetUp(root);
        String title = "[handed-over] " + "a".repeat(45) + "b";
        String goal = title + " tail beyond the sixty character title limit";
        List<String> args = new ArrayList<>(tagged(plan, "--apply"));
        args.set(args.indexOf("[handed-over] fix a | b"), goal);

        Result applied = add(root, args);

        assertEquals(0, applied.exit(), applied.stderr());
        String row = text(plan).lines().filter(line -> line.contains("T-NEW")).findFirst().orElseThrow();
        assertTrue(row.contains("| " + title + " |"), row);
        assertFalse(row.contains("tail beyond"), row);
        assertTrue(text(root.resolve("entries/T-NEW.md")).contains(goal));
    }

    @Test
    void aPointerAddRefusesAnExistingEntryFileAndWritesNothing(@TempDir Path root) throws Exception {
        Path plan = pointerSetUp(root);
        Fixtures.write(root.resolve("entries/T-NEW.md"), "orphan\n");
        byte[] before = Files.readAllBytes(plan);

        Result result = add(root, tagged(plan, "--apply"));

        assertEquals(4, result.exit());
        assertTrue(result.stderr().contains("already exists"), result.stderr());
        assertArrayEquals(before, Files.readAllBytes(plan));
        assertEquals("orphan\n", text(root.resolve("entries/T-NEW.md")));
    }

    @Test
    void aPlanChangedBetweenReadAndWriteLeavesNoEntryFile(@TempDir Path root) throws Exception {
        Path plan = pointerSetUp(root);
        CoordAddEntry command = new CoordAddEntry();
        command.beforeWrite = () -> {
            try {
                Files.writeString(plan, "changed\n", StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        Result result = add(command, root, tagged(plan, "--apply"));

        assertEquals(4, result.exit());
        assertFalse(Files.exists(root.resolve("entries/T-NEW.md")));
    }

    @Test
    void commitKbOfAPointerAddStagesThePlanAndTheEntryFile(@TempDir Path root) throws Exception {
        setUp(root);
        Path kb = root.resolve("kbrepo");
        Path plan = Fixtures.write(kb.resolve("plans/coordinator-plan.md"), fixture("tags/plan-add-pointer.md"));
        Fixtures.write(kb.resolve("plans/entries/T-L.md"), validEntry("T-L"));
        initKb(kb);
        git(kb, "add", "plans");
        git(kb, "commit", "-q", "-m", "plan");

        Result result = add(root, tagged(plan, "--apply", "--commit-kb"));

        assertEquals(0, result.exit(), result.stderr());
        assertEquals("plans/coordinator-plan.md\nplans/entries/T-NEW.md",
                git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals("", git(kb, "status", "--porcelain"));
    }

    @Test
    void lintReportsAMissingEntryAnOrphanAndAMissingSection(@TempDir Path root) throws Exception {
        Path plan = pointerSetUp(root);
        Files.delete(root.resolve("entries/T-L.md"));
        Fixtures.write(root.resolve("entries/T-X.md"), validEntry("T-X"));
        Result missing = check(root, plan);
        assertEquals(1, missing.exit());
        assertTrue(missing.stdout().contains("entry-missing: T-L entries/T-L.md"), missing.stdout());
        assertTrue(missing.stdout().contains("entry-orphan: entries/T-X.md"), missing.stdout());

        Fixtures.write(root.resolve("entries/T-L.md"), "# T-L\n\n## Goal\n\nx\n");
        Result sections = check(root, plan);
        assertTrue(sections.stdout().contains("entry-section-missing: T-L lacks '## Verify'"), sections.stdout());
        assertTrue(sections.stdout().contains("entry-section-missing: T-L lacks '## Next action'"), sections.stdout());
        assertFalse(sections.stdout().contains("lacks '## Goal'"), sections.stdout());
    }

    @Test
    void commitKbCommitsOnlyThePlanAndItsEntryAndNeverPushes(@TempDir Path root) throws Exception {
        Path plan = committedPlan(root);
        Path kb = root.resolve("kbrepo");
        Fixtures.write(kb.resolve("other.md"), "staged elsewhere\n");
        git(kb, "add", "other.md");
        List<List<String>> calls = new ArrayList<>();
        CoordAddEntry command = new CoordAddEntry();
        command.git = (dir, stdin, args) -> {
            calls.add(args);
            return GitRunner.REAL.run(dir, stdin, args);
        };

        Result result = add(command, root, tagged(plan, "--apply", "--commit-kb"));

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("kb: committed "), result.stdout());
        assertEquals("plans/coordinator-plan.md\nplans/entries/T-NEW.md",
                git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals("coordinator-plan: add T-NEW", git(kb, "log", "-1", "--format=%s"));
        assertEquals("A  other.md", git(kb, "status", "--porcelain"));
        assertFalse(calls.stream().anyMatch(call -> call.contains("push")), calls.toString());
    }
}
