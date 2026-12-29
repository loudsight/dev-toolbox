package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synthetic plans and objective documents only; the real kb/plans/coordinator-plan.md is never read here. */
class CoordNextTest {

    private static final String TODAY = "2026-11-20";
    private static final String HEADER = """
            # Coordinator plan

            **Handover 2026-11-20** fixture.

            ## Tasks

            | id | goal | tree | status | sha | verify | next action | serves | class | why | modules | blocked-by |
            |---|---|---|---|---|---|---|---|---|---|---|---|
            """;

    private static String fixture(String name) throws IOException {
        try (InputStream in = Objects.requireNonNull(CoordNextTest.class.getResourceAsStream("/coord-check-plan/" + name), name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** One plan entry with a dated why. */
    private static String row(String id, String status, String serves, String entryClass, String modules,
            String blockedBy) {
        return "| " + id + " | goal | - | " + status + " | - | mvn | dispatch | " + serves + " | " + entryClass
                + " | owner 2026-11-20 | " + modules + " | " + blockedBy + " |\n";
    }

    private static String ready(String id, String serves, String entryClass, String modules) {
        return row(id, "ready", serves, entryClass, modules, "-");
    }

    /** The objectives/roadmap fixtures at their default paths, {@code config}, and a plan of {@code rows}. */
    private static Path setUp(Path root, String config, String... rows) throws IOException {
        Fixtures.write(root.resolve("kb/PROJECT_OBJECTIVES.md"), fixture("tags/next-objectives.md"));
        Fixtures.write(root.resolve("kb/PROJECT_ROADMAP.md"), fixture("tags/next-roadmap.md"));
        Fixtures.write(root.resolve(".syn/config.properties"), config);
        return Fixtures.write(root.resolve("plan.md"), HEADER + String.join("", rows));
    }

    private static Path mixed(Path root) throws IOException {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.lane.owner-utility.cap=1\n");
        return Fixtures.write(plan, fixture("tags/next-mixed.md"));
    }

    private static Result next(Path root, Path plan) throws Exception {
        return next(root, plan, TODAY);
    }

    private static Result next(Path root, Path plan, String today) throws Exception {
        return Fixtures.run(new CoordNext(), root, "--plan", plan.toString(), "--today", today);
    }

    private static List<String> lines(Result result) {
        return result.stdout().lines().toList();
    }

    private static List<String> ranks(Result result) {
        return lines(result).stream().filter(line -> line.startsWith("rank ")).toList();
    }

    /** The ids of the rank lines, in rank order. */
    private static List<String> rankedIds(Result result) {
        return ranks(result).stream().map(line -> line.substring(line.indexOf("  ") + 2, line.indexOf("  ["))).toList();
    }

    private static boolean has(Result result, String line) {
        return lines(result).contains(line);
    }

    private static boolean startsWith(Result result, String prefix) {
        return lines(result).stream().anyMatch(line -> line.startsWith(prefix));
    }

    @Test
    void thePriorityObjectiveParagraphIsPrintedFirst(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-A", "-", "ops", "mod-a"));
        Files.writeString(plan, Files.readString(plan).replace("## Tasks",
                "**PRIORITY OBJECTIVE (fixture):**\nfinish the widget first.\n\n## Tasks"));

        Result result = next(root, plan);

        assertEquals(List.of("**PRIORITY OBJECTIVE (fixture):**", "finish the widget first.",
                "This objective outranks the ranking below."),
                lines(result).subList(0, 3), result.stdout() + result.stderr());
    }

    @Test
    void withoutAPriorityObjectiveNothingIsSaidToOutrankTheRanking(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-A", "-", "ops", "mod-a"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stdout() + result.stderr());
        assertFalse(result.stdout().contains("outranks the ranking"), result.stdout());
    }

    @Test
    void missingDispatchMaxWithReadyRowsExitsFourNamingTheKey(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "", ready("T-L", "obj-revenue", "enabler", "webapps/a"));

        Result result = next(root, plan);

        assertEquals(4, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("coord.dispatch.max"), result.stderr());
        assertTrue(ranks(result).isEmpty(), result.stdout());
        assertTrue(has(result, "rank: none"), result.stdout());
        assertTrue(has(result, "  T-L: refused: coord.dispatch.max not set"), result.stdout());
    }

    @Test
    void missingUtilityCapWithAReadyUtilityRowExitsFourAndRanksNothingFromThatLane(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-L", "obj-revenue", "enabler", "webapps/a"),
                ready("T-U", "obj-infra", "owner-utility", "modules/ledger"));

        Result result = next(root, plan);

        assertEquals(4, result.exit(), result.stdout());
        assertTrue(result.stderr().contains("coord.lane.owner-utility.cap"), result.stderr());
        assertFalse(result.stderr().contains("coord.dispatch.max"), result.stderr());
        assertFalse(result.stderr().contains("tooling"), result.stderr());
        assertFalse(startsWith(result, "rank ") && result.stdout().contains("[owner-utility]"), result.stdout());
        assertTrue(has(result, "  T-U: refused: coord.lane.owner-utility.cap not set"), result.stdout());
    }

    @Test
    void missingUtilityCapWithNoReadyUtilityRowRanksNormally(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-L", "obj-revenue", "enabler", "webapps/a"),
                row("T-U", "running", "obj-infra", "owner-utility", "modules/ledger", "-"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("rank 1  T-L  [enabler]  enabler, serves obj-revenue"), ranks(result), result.stdout());
    }

    @Test
    void twoReadyExpeditesRankOnlyOneUnderCapOne(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-X1", "obj-infra", "expedite", "platform/a"),
                ready("T-X2", "obj-infra", "expedite", "platform/b"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("rank 1  T-X1  [expedite]  expedite (coord.expedite.cap=1)"), ranks(result),
                result.stdout());
        assertTrue(has(result, "  T-X2: cap reached: 1 expedite in flight (coord.expedite.cap=1)"), result.stdout());
    }

    @Test
    void anExpediteInFlightBlocksAReadyOne(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-R", "done-unlanded", "obj-infra", "expedite", "platform/a", "-"),
                ready("T-X", "obj-infra", "expedite", "platform/b"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(ranks(result).isEmpty(), result.stdout());
        assertTrue(has(result, "  T-X: cap reached: 1 expedite in flight (coord.expedite.cap=1)"), result.stdout());
    }

    @Test
    void aFixedDateRowIsNotRankedTheDayBeforeItsStartAndIsRankedOnIt(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.fixed-date.buffer-days=2\n",
                ready("T-F", "obj-infra", "fixed-date due 2026-12-01 est 3d", "platform/f"));

        Result before = next(root, plan, "2026-11-25");
        Result on = next(root, plan, "2026-11-26");

        assertEquals(0, before.exit(), before.stderr());
        assertTrue(ranks(before).isEmpty(), before.stdout());
        assertTrue(has(before, "  T-F: fixed-date not started (start 2026-11-26)"), before.stdout());
        assertEquals(List.of("rank 1  T-F  [fixed-date]  fixed-date due 2026-12-01 est 3d, start by 2026-11-26"),
                ranks(on), on.stdout());
    }

    @Test
    void aFixedDateRowPastItsDueLessEstimateIsMarkedLate(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.fixed-date.buffer-days=2\n",
                ready("T-F", "obj-infra", "fixed-date due 2026-12-01 est 3d", "platform/f"));

        Result onTime = next(root, plan, "2026-11-28");
        Result late = next(root, plan, "2026-11-29");

        assertFalse(onTime.stdout().contains("LATE"), onTime.stdout());
        assertTrue(startsWith(onTime, "rank 1  T-F"), onTime.stdout());
        assertEquals(List.of("rank 1  T-F  [fixed-date]  LATE: fixed-date due 2026-12-01 est 3d, start by "
                + "2026-11-26, past due less estimate"), ranks(late), late.stdout());
    }

    @Test
    void fixedDateRowsRankEarliestStartFirstAndAheadOfEnabler(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.fixed-date.buffer-days=0\n",
                ready("T-L", "step-reach", "enabler", "webapps/l"),
                ready("T-F2", "obj-infra", "fixed-date due 2026-11-25 est 1d", "platform/f2"),
                ready("T-F1", "obj-infra", "fixed-date due 2026-11-21 est 1d", "platform/f1"));

        Result result = next(root, plan);

        assertEquals(List.of("T-F1", "T-L"), rankedIds(result),
                result.stdout());
        assertTrue(has(result, "  T-F2: fixed-date not started (start 2026-11-24)"), result.stdout());
    }

    @Test
    void enablerRowsRankByStepOrderThenObjectiveOrderThenTableOrder(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=6\n",
                ready("T-A", "obj-revenue", "enabler", "webapps/a"),
                ready("T-B", "obj-audience", "enabler", "webapps/b"),
                ready("T-C", "step-pay", "enabler", "webapps/c"),
                ready("T-D", "step-reach", "enabler", "webapps/d"),
                ready("T-E", "obj-revenue", "enabler", "webapps/e"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("rank 1  T-D  [enabler]  enabler, serves step-reach",
                "rank 2  T-C  [enabler]  enabler, serves step-pay",
                "rank 3  T-A  [enabler]  enabler, serves obj-revenue",
                "rank 4  T-E  [enabler]  enabler, serves obj-revenue",
                "rank 5  T-B  [enabler]  enabler, serves obj-audience"), ranks(result), result.stdout());
    }

    @Test
    void aUtilityRowIsNeverRankedAheadOfAReadyEnablerRow(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=2\ncoord.lane.owner-utility.cap=1\n",
                ready("T-U", "obj-infra", "owner-utility", "modules/ledger"),
                ready("T-L1", "obj-revenue", "enabler", "webapps/a"),
                ready("T-L2", "obj-audience", "enabler", "webapps/b"));

        Result result = next(root, plan);

        assertEquals(List.of("rank 1  T-L1  [enabler]  enabler, serves obj-revenue",
                "rank 2  T-L2  [enabler]  enabler, serves obj-audience"), ranks(result), result.stdout());
        assertTrue(has(result, "  T-U: dispatch width reached (coord.dispatch.max=2)"), result.stdout());
    }

    @Test
    void aUtilityRowTakesAFreeSlotWhenNoEnablerRowIsReady(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=2\ncoord.lane.owner-utility.cap=1\n",
                ready("T-U", "obj-infra", "owner-utility", "modules/ledger"),
                row("T-L", "blocked", "obj-revenue", "enabler", "webapps/a", "-"));

        Result result = next(root, plan);

        assertEquals(List.of("rank 1  T-U  [owner-utility]  owner-utility lane (coord.lane.owner-utility.cap=1)"),
                ranks(result), result.stdout());
    }

    @Test
    void utilityCapOneWithARunningUtilityRowHoldsAReadyOneBack(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.lane.owner-utility.cap=1\n",
                row("T-R", "running", "obj-infra", "owner-utility", "modules/prices", "-"),
                ready("T-U", "obj-infra", "owner-utility", "modules/ledger"));

        Result result = next(root, plan);

        assertTrue(ranks(result).isEmpty(), result.stdout());
        assertTrue(has(result, "  T-U: cap reached: 1 owner-utility in flight (coord.lane.owner-utility.cap=1)"),
                result.stdout());
    }

    @Test
    void toolingRowsStayWithinTheirCap(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.lane.tooling.cap=1\n",
                ready("T-T1", "none", "tooling", "build/a"), ready("T-T2", "none", "tooling", "build/b"));

        Result result = next(root, plan);

        assertEquals(List.of("rank 1  T-T1  [tooling]  tooling lane (coord.lane.tooling.cap=1)"), ranks(result),
                result.stdout());
        assertTrue(has(result, "  T-T2: cap reached: 1 tooling in flight (coord.lane.tooling.cap=1)"), result.stdout());
    }

    @Test
    void opsRowsStayWithinTheirShareOfTheWidth(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.lane.ops.share=0.5\n",
                ready("T-O1", "none", "ops", "host:dev"), ready("T-O2", "none", "ops", "host:staging"),
                ready("T-O3", "none", "ops", "kb"));
        Path small = Fixtures.write(root.resolve("small.md"), HEADER + ready("T-O1", "none", "ops", "host:dev")
                + ready("T-O2", "none", "ops", "host:staging"));

        Result result = next(root, plan);

        assertEquals(2, ranks(result).size(), result.stdout());
        assertTrue(has(result, "  T-O3: share reached: 2 ops slot(s) of 4 (coord.lane.ops.share=0.5)"),
                result.stdout());
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.dispatch.max=4\ncoord.lane.ops.share=0.1\n");
        assertEquals(1, ranks(next(root, small)).size());
    }

    @Test
    void aReadyRowSharingAModuleWithARunningRowWaits(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-R", "running", "obj-revenue", "enabler", "build/syn", "-"),
                ready("T-N", "obj-revenue", "enabler", "build/syn/syn-plugin-repo"),
                ready("T-S", "obj-revenue", "enabler", "build/syn"),
                ready("T-OK", "obj-revenue", "enabler", "build/synergy"));

        Result result = next(root, plan);

        assertEquals(List.of("rank 1  T-OK  [enabler]  enabler, serves obj-revenue"), ranks(result), result.stdout());
        assertTrue(has(result, "  T-N: shares module build/syn/syn-plugin-repo ~ build/syn with running T-R"),
                result.stdout());
        assertTrue(has(result, "  T-S: shares module build/syn with running T-R"), result.stdout());
    }

    @Test
    void aReadyRowSharingAModuleWithAHigherRankedRowWaits(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                ready("T-A", "obj-revenue", "enabler", "webapps/a"),
                ready("T-B", "obj-revenue", "enabler", "webapps/a/sub"));

        Result result = next(root, plan);

        assertEquals(List.of("rank 1  T-A  [enabler]  enabler, serves obj-revenue"), ranks(result), result.stdout());
        assertTrue(has(result, "  T-B: shares module webapps/a/sub ~ webapps/a with T-A (rank 1)"), result.stdout());
    }

    @Test
    void pseudoModulesConflictOnlyWhenEqual(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=6\n",
                ready("T-K", "obj-revenue", "enabler", "kb"),
                ready("T-KP", "obj-revenue", "enabler", "kb/plans"),
                ready("T-H1", "obj-revenue", "enabler", "host:dev"),
                ready("T-H2", "obj-revenue", "enabler", "host:staging"),
                ready("T-H3", "obj-revenue", "enabler", "host:dev"));

        Result result = next(root, plan);

        assertEquals(4, ranks(result).size(), result.stdout());
        assertTrue(has(result, "  T-H3: shares module host:dev with T-H1 (rank 3)"), result.stdout());
    }

    @Test
    void aDependencyNotLandedWaits(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-DEP", "ready", "obj-revenue", "enabler", "webapps/d", "-"),
                row("T-GO", "landed", "obj-revenue", "enabler", "webapps/g", "-"),
                row("T-W", "ready", "obj-revenue", "enabler", "webapps/w", "T-DEP; T-GO"),
                row("T-OK", "ready", "obj-revenue", "enabler", "webapps/o", "T-GO"));

        Result result = next(root, plan);

        assertEquals(List.of("T-DEP", "T-OK"), rankedIds(result),
                result.stdout());
        assertTrue(has(result, "  T-W: dependency not landed: T-DEP (ready)"), result.stdout());
    }

    @Test
    void aDependencyOnlyTheLedgerKnowsIsLanded(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-W", "ready", "obj-revenue", "enabler", "webapps/w", "T-ARCHIVED"));
        Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"),
                "date\tentry\tsha\tserves\n2026-11-18\tT-ARCHIVED\taaaaaaaa\tobj-revenue\n");

        Result result = next(root, plan);

        assertEquals(List.of("T-W"), rankedIds(result), result.stdout());
    }

    @Test
    void aDependencyInNeitherPlanNorLedgerStaysUnknown(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-W", "ready", "obj-revenue", "enabler", "webapps/w", "T-NOPE"));
        Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"),
                "date\tentry\tsha\tserves\n2026-11-18\tT-ARCHIVED\taaaaaaaa\tobj-revenue\n");

        Result result = next(root, plan);

        assertEquals(List.of(), rankedIds(result), result.stdout());
        assertTrue(has(result, "  T-W: dependency not landed: T-NOPE (unknown row id)"), result.stdout());
    }

    @Test
    void aReopenedLedgerEntryIsNotLanded(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-W", "ready", "obj-revenue", "enabler", "webapps/w", "T-ARCHIVED"));
        Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"), "date\tentry\tsha\tserves\n2026-11-18\tT-ARCHIVED\taaaaaaaa\tobj-revenue\n2026-11-19\tT-ARCHIVED\taaaaaaaa\treopened\n");

        Result result = next(root, plan);

        assertTrue(has(result, "  T-W: dependency not landed: T-ARCHIVED (unknown row id)"), result.stdout());
    }

    @Test
    void ownerBlockedRowsGoToTheOwnerList(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                row("T-O", "ready", "obj-revenue", "enabler", "webapps/o", "owner: approve the spend"),
                row("T-B", "blocked", "obj-revenue", "enabler", "webapps/b", "owner: open /networth"));

        Result result = next(root, plan);

        assertTrue(ranks(result).isEmpty(), result.stdout());
        int owner = lines(result).indexOf("owner:");
        assertTrue(owner > 0, result.stdout());
        assertEquals(List.of("  T-O: approve the spend", "  T-B: open /networth"),
                lines(result).subList(owner + 1, owner + 3), result.stdout());
    }

    @Test
    void untaggedMalformedAndUnresolvedRowsAreUnranked(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n",
                ready("T-NC", "obj-revenue", "-", "webapps/a"),
                ready("T-NS", "-", "enabler", "webapps/a"),
                ready("T-MC", "obj-revenue", "soon", "webapps/a"),
                ready("T-MS", "the revenue one", "enabler", "webapps/a"),
                ready("T-UR", "obj-nowhere", "enabler", "webapps/a"),
                ready("T-NOUT", "obj-infra", "enabler", "webapps/a"));

        Result result = next(root, plan);

        assertTrue(ranks(result).isEmpty(), result.stdout());
        assertTrue(has(result, "  T-NC: untagged: no class"), result.stdout());
        assertTrue(has(result, "  T-NS: untagged: no serves"), result.stdout());
        assertTrue(startsWith(result, "  T-MC: malformed class 'soon'"), result.stdout());
        assertTrue(startsWith(result, "  T-MS: malformed serves 'the revenue one'"), result.stdout());
        assertTrue(has(result, "  T-UR: serves obj-nowhere unresolved: no objectives/roadmap id line declares it"),
                result.stdout());
        assertTrue(has(result, "  T-NOUT: enabler row serves no outcome objective (nor a step of one)"), result.stdout());
    }

    @Test
    void aRowWithNoModulesIsUnranked(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=4\n", ready("T-M", "obj-revenue", "enabler", "-"));

        Result result = next(root, plan);

        assertTrue(ranks(result).isEmpty(), result.stdout());
        assertTrue(has(result, "  T-M: no modules: conflicts cannot be checked"), result.stdout());
    }

    @Test
    void theDispatchListIsCutAtTheWidth(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=2\n",
                ready("T-A", "obj-revenue", "enabler", "webapps/a"),
                ready("T-B", "obj-revenue", "enabler", "webapps/b"),
                ready("T-C", "obj-revenue", "enabler", "webapps/c"));

        Result result = next(root, plan);

        assertEquals(2, ranks(result).size(), result.stdout());
        assertTrue(has(result, "  T-C: dispatch width reached (coord.dispatch.max=2)"), result.stdout());
    }

    @Test
    void textOutputIsRankLinesThenSectionsThenTheFloor(@TempDir Path root) throws Exception {
        Path plan = mixed(root);

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of(
                "rank 1  T-X  [expedite]  expedite (coord.expedite.cap=1)",
                "rank 2  T-L1  [enabler]  enabler, serves step-pay",
                "rank 3  T-U  [owner-utility]  owner-utility lane (coord.lane.owner-utility.cap=1)",
                "waiting:",
                "  T-DEP: dependency not landed: T-RUN (running)",
                "  T-L2: shares module build/syn/syn-plugin-repo ~ build/syn with running T-RUN",
                "owner:",
                "  T-O: approve the spend",
                "unranked:",
                "  T-NO: untagged: no class",
                "floor: not measured (coord.floor.percent and coord.floor.window-days unset)"), lines(result),
                result.stdout());
    }

    @Test
    void thePlanFileIsNotChanged(@TempDir Path root) throws Exception {
        Path plan = mixed(root);
        byte[] before = Files.readAllBytes(plan);

        assertFalse(ranks(next(root, plan)).isEmpty());
        Fixtures.runJson(new CoordNext(), root, "--plan", plan.toString(), "--today", TODAY);

        assertArrayEquals(before, Files.readAllBytes(plan));
    }

    @Test
    void jsonParsesAndCarriesTheFields(@TempDir Path root) throws Exception {
        Path plan = mixed(root);
        Result result = Fixtures.runJson(new CoordNext(), root, "--plan", plan.toString(), "--today", TODAY);
        assertEquals(0, result.exit(), result.stderr());
        JsonNode json = JsonMapper.builder().build().readTree(result.stdout());

        assertEquals(TODAY, json.path("today").asString(""));
        assertEquals(4, json.path("settings").path("coord.dispatch.max").asInt(0));
        assertEquals(1, json.path("settings").path("coord.expedite.cap").asInt(0));
        assertTrue(json.path("settings").path("coord.lane.tooling.cap").isNull(), json.toString());
        JsonNode first = json.path("dispatch").path(1);
        assertEquals(2, first.path("rank").asInt(0));
        assertEquals("T-L1", first.path("id").asString(""));
        assertEquals("enabler", first.path("class").asString(""));
        assertEquals("step-pay", first.path("serves").path(0).asString(""));
        assertEquals("webapps/a", first.path("modules").path(0).asString(""));
        assertEquals("enabler, serves step-pay", first.path("reason").asString(""));
        assertEquals("T-DEP", json.path("waiting").path(0).path("id").asString(""));
        assertTrue(json.path("waiting").path(0).path("reason").asString("").startsWith("dependency not landed"));
        assertEquals("approve the spend", json.path("owner").path(0).path("action").asString(""));
        assertEquals("untagged: no class", json.path("unranked").path(0).path("reason").asString(""));
        assertTrue(json.path("refused").isNull(), json.toString());
        assertEquals("not-measured", json.path("floor").path("status").asString(""));
    }

    @Test
    void jsonNamesTheMissingKeysWhenRefused(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "", ready("T-L", "obj-revenue", "enabler", "webapps/a"));
        Result result = Fixtures.runJson(new CoordNext(), root, "--plan", plan.toString(), "--today", TODAY);

        assertEquals(4, result.exit());
        JsonNode json = JsonMapper.builder().build().readTree(result.stdout());
        assertEquals("coord.dispatch.max", json.path("refused").path("missingKeys").path(0).asString(""));
        assertEquals(0, json.path("dispatch").size());
    }

    @Test
    void aMissingPlanOrMalformedSettingExitsTwo(@TempDir Path root) throws Exception {
        Path plan = setUp(root, "coord.dispatch.max=many\n", ready("T-L", "obj-revenue", "enabler", "webapps/a"));

        Result malformed = next(root, plan);
        Fixtures.write(root.resolve(".syn/config.properties"), "");
        Result missing = next(root, root.resolve("absent.md"));

        assertEquals(2, malformed.exit());
        assertTrue(malformed.stderr().contains("coord.dispatch.max='many'"), malformed.stderr());
        assertEquals(2, missing.exit());
        assertEquals("", missing.stdout());
        assertTrue(missing.stderr().contains("absent.md"), missing.stderr());
    }

    /** One of the two entries landed in the last 7 days serves an outcome objective: 50%. */
    private static final String LEDGER = """
            date\tentry\tsha\tserves
            2026-11-18\tT-P1\taaaaaaaa\tobj-revenue
            2026-11-19\tT-P2\tbbbbbbbb\tobj-infra
            """;

    /** An enabler, then a utility row serving no outcome before one serving an outcome; utility cap 1. */
    private static Path floorPlan(Path root, String percent, boolean withLedger) throws IOException {
        Path plan = setUp(root, "coord.dispatch.max=4\ncoord.lane.owner-utility.cap=1\ncoord.floor.percent=" + percent
                + "\ncoord.floor.window-days=7\n",
                ready("T-U1", "obj-infra", "owner-utility", "webapps/u1"),
                ready("T-U2", "obj-revenue", "owner-utility", "webapps/u2"),
                ready("T-L", "obj-revenue", "enabler", "webapps/l"));
        if (withLedger) {
            Fixtures.write(root.resolve("kb/plans/landed-ledger.tsv"), LEDGER);
        }
        return plan;
    }

    @Test
    void belowTheFloorOutcomeEntriesGoFirstAndTheReasonSaysWhy(@TempDir Path root) throws Exception {
        Path plan = floorPlan(root, "60", true);

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("T-L", "T-U2"), rankedIds(result), result.stdout());
        assertTrue(ranks(result).get(0).contains("floor below"), result.stdout());
        assertTrue(ranks(result).get(1).contains("floor below"), result.stdout());
        assertTrue(startsWith(result, "  T-U1: cap reached"), result.stdout());
        assertTrue(has(result, "floor: 50% of 2 landed in 7 days serve outcome objectives (floor 60%): below"),
                result.stdout());
    }

    @Test
    void atOrAboveTheFloorTheOrderIsUnchanged(@TempDir Path root) throws Exception {
        Path plan = floorPlan(root, "50", true);

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("T-L", "T-U1"), rankedIds(result), result.stdout());
        assertTrue(ranks(result).stream().noneMatch(line -> line.contains("floor")), result.stdout());
        assertTrue(has(result, "floor: 50% of 2 landed in 7 days serve outcome objectives (floor 50%): at-or-above"),
                result.stdout());
    }

    @Test
    void aMissingLedgerIsNotMeasuredAndChangesNoOrder(@TempDir Path root) throws Exception {
        Path plan = floorPlan(root, "60", false);

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertEquals(List.of("T-L", "T-U1"), rankedIds(result), result.stdout());
        assertTrue(has(result, "floor: not measured (no ledger at " + root.resolve("kb/plans/landed-ledger.tsv") + ")"),
                result.stdout());
    }

    @Test
    void jsonCarriesTheFloorVerdict(@TempDir Path root) throws Exception {
        Path plan = floorPlan(root, "60", true);

        Result result = Fixtures.runJson(new CoordNext(), root, "--plan", plan.toString(), "--today", TODAY);

        JsonNode json = JsonMapper.builder().build().readTree(result.stdout());
        assertEquals("below", json.path("floor").path("status").asString(""));
        assertTrue(json.path("floor").path("text").asString("").endsWith(": below"), json.toString());
    }

    @Test
    void aRepoWithNoObjectivesOrRoadmapStillRanksReadyRows(@TempDir Path root) throws Exception {
        Path plan = Fixtures.write(root.resolve("plan.md"), HEADER + ready("T-SOLO", "-", "enabler", "mod-a"));

        Result result = next(root, plan);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("T-SOLO"), result.stdout());
        assertFalse(Files.exists(root.resolve("kb/PROJECT_OBJECTIVES.md")));
    }

    @Test
    void thePlanSettingNamesTheDefaultPlan(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve("docs/work.md"), HEADER + ready("T-SOLO", "-", "enabler", "mod-a"));
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.plan=docs/work.md\n");

        Result result = Fixtures.run(new CoordNext(), root, "--today", TODAY);

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("T-SOLO"), result.stdout());
    }
}
