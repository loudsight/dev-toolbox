package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** The dispatch order, floor, serves measure, unblocking and the backlog gates, over inline plans. */
class DispatchOrderTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-01");

    private static final ObjectiveRegistry REGISTRY = ObjectiveRegistry.read(List.of(
            new ObjectiveRegistry.Source(ObjectiveRegistry.Role.OBJECTIVES, "docs/objectives.md", """
                    ## Primary Objectives

                    ### 1. Revenue
                    <!-- objective: obj-revenue kind=revenue status=active -->

                    ### 2. Infra
                    <!-- objective: obj-infra kind=infra status=active -->
                    """, null),
            new ObjectiveRegistry.Source(ObjectiveRegistry.Role.ROADMAP, "docs/roadmap.md", """
                    ### NEXT: go

                    1. Ship it.
                       <!-- objective: step-ship status=active parent=obj-revenue -->
                    """, null)));

    private static final String HEADER = """
            **Handover 2026-12-01 (state).**

            | id | status | class | serves | modules | blocked-by | sha | title | entry |
            |---|---|---|---|---|---|---|---|---|
            """;

    private static CoordPlan plan(String... rows) {
        return CoordPlan.parse(HEADER + String.join("\n", rows) + "\n");
    }

    private static CoordSettings settings(Map<String, String> values) {
        return CoordSettings.of(key -> Optional.ofNullable(values.get(key)));
    }

    private static final Map<String, String> POLICY = Map.of(
            CoordSettings.DISPATCH_MAX, "2",
            CoordSettings.FIXED_DATE_BUFFER_DAYS, "1",
            CoordSettings.OPS_SHARE, "0.5",
            CoordSettings.OWNER_UTILITY_CAP, "1",
            CoordSettings.TOOLING_CAP, "1");

    private static final FloorStatus NO_FLOOR = new FloorStatus.NotMeasured("test");

    @Test
    void ranksEnablersThenToolingAndCutsAtTheConfiguredWidth() {
        CoordPlan plan = plan(
                "| T-E1 | ready | enabler | step-ship | mod-a | - | - | a | entries/T-E1.md |",
                "| T-E2 | ready | enabler | obj-revenue | mod-b | - | - | b | entries/T-E2.md |",
                "| T-T1 | ready | tooling | none | mod-c | - | - | c | entries/T-T1.md |",
                "| T-U1 | ready | - | - | mod-d | - | - | d | entries/T-U1.md |",
                "| T-O1 | blocked | enabler | obj-revenue | mod-e | owner: sign it | - | e | entries/T-O1.md |",
                "| T-W1 | ready | enabler | obj-revenue | mod-f | T-E1 | - | f | entries/T-W1.md |");

        DispatchOrder.Result result = DispatchOrder.of(plan, TODAY, REGISTRY, settings(POLICY), NO_FLOOR);

        assertEquals(List.of("T-E1", "T-E2"), result.dispatch().stream().map(DispatchOrder.Ranked::id).toList());
        assertEquals("T-T1", result.waiting().stream().filter(note -> note.text().contains("width"))
                .findFirst().orElseThrow().id());
        assertTrue(result.waiting().stream().anyMatch(note -> "T-W1".equals(note.id())
                && note.text().contains("dependency not landed")), result.waiting().toString());
        assertEquals("T-O1", result.owner().getFirst().id());
        assertEquals("T-U1", result.unranked().getFirst().id());
        assertFalse(result.refused());
    }

    @Test
    void aLaneWhoseSettingIsUnsetIsRefusedAndNamesTheKey() {
        CoordPlan plan = plan("| T-T1 | ready | tooling | none | mod-c | - | - | c | entries/T-T1.md |");

        DispatchOrder.Result result = DispatchOrder.of(plan, TODAY, REGISTRY,
                settings(Map.of(CoordSettings.DISPATCH_MAX, "3")), NO_FLOOR);

        assertTrue(result.refused());
        assertEquals(List.of(CoordSettings.TOOLING_CAP), result.missingKeys());
        assertTrue(result.dispatch().isEmpty());
        assertTrue(DispatchOrderFormat.text(result).startsWith("refused: " + CoordSettings.TOOLING_CAP), "text");
    }

    @Test
    void aRunningRowBlocksARowSharingItsModuleAndALandedLedgerIdSatisfiesADependency() {
        CoordPlan plan = plan(
                "| T-R | running | enabler | obj-revenue | mod-a | - | - | a | entries/T-R.md |",
                "| T-S | ready | enabler | obj-revenue | mod-a | - | - | b | entries/T-S.md |",
                "| T-D | ready | enabler | obj-revenue | mod-d | T-GONE | - | c | entries/T-D.md |");

        DispatchOrder.Result result = DispatchOrder.of(plan, TODAY, REGISTRY, settings(POLICY), NO_FLOOR,
                Set.of("T-GONE"));

        assertEquals(List.of("T-D"), result.dispatch().stream().map(DispatchOrder.Ranked::id).toList());
        assertTrue(result.waiting().getFirst().text().contains("shares module mod-a with running T-R"),
                result.waiting().toString());
    }

    @Test
    void belowTheFloorOutcomeServingToolingRowsGoFirstAndTheReasonSaysSo() {
        CoordPlan plan = plan(
                "| T-A | ready | tooling | none | mod-a | - | - | a | entries/T-A.md |",
                "| T-B | ready | tooling | obj-revenue | mod-b | - | - | b | entries/T-B.md |");
        Map<String, String> values = new java.util.HashMap<>(POLICY);
        values.put(CoordSettings.TOOLING_CAP, "2");
        CoordSettings settings = settings(values);
        FloorStatus below = new FloorStatus.Measured(
                new ServesMeasure(TODAY, OptionalInt.of(14), 4, 1, List.of()), 50);

        DispatchOrder.Result result = DispatchOrder.of(plan, TODAY, REGISTRY, settings, below);

        assertEquals("T-B", result.dispatch().getFirst().id());
        assertTrue(result.dispatch().getFirst().reason().contains("floor below: outcome entries first"));
        assertTrue(result.dispatch().get(1).reason().contains("after outcome entries"));
        assertEquals("below", result.floor().status());
        ObjectNode json = DispatchOrderFormat.json(result);
        assertEquals("T-B", json.get("dispatch").get(0).get("id").asString());
        assertEquals(2, json.get("settings").get(CoordSettings.TOOLING_CAP).asInt());
    }

    @Test
    void floorIsNotMeasuredUntilBothSettingsAndALedgerExist() {
        LedgerFile missing = LedgerFile.read(Path.of("no-such-dir", "ledger.tsv"));

        FloorStatus unset = FloorStatus.of(settings(Map.of(CoordSettings.FLOOR_PERCENT, "40")), missing, REGISTRY, TODAY);
        assertEquals("floor: not measured (" + CoordSettings.FLOOR_WINDOW_DAYS + " unset)", unset.text());

        FloorStatus noFile = FloorStatus.of(settings(Map.of(CoordSettings.FLOOR_PERCENT, "40",
                CoordSettings.FLOOR_WINDOW_DAYS, "7")), missing, REGISTRY, TODAY);
        assertInstanceOf(FloorStatus.NotMeasured.class, noFile);
        assertTrue(noFile.text().contains("no ledger at"), noFile.text());
    }

    @Test
    void servesMeasureCountsOnlyLandedEntriesInsideTheWindow() {
        LandedLedger ledger = LandedLedger.parse("""
                date\tentry\tsha\tserves
                2026-11-30\tT-A\taaa1111\tobj-revenue
                2026-11-29\tT-B\tbbb2222\tobj-infra
                2026-11-28\tT-C\tccc3333\tstep-ship,obj-infra
                2026-11-20\tT-OLD\tddd4444\tobj-revenue
                2026-11-30\tT-B\tbbb2222\treopened
                """);

        ServesMeasure measure = ServesMeasure.of(ledger, REGISTRY, TODAY, OptionalInt.of(7));

        assertEquals(2, measure.total());
        assertEquals(2, measure.outcome());
        assertEquals(0, measure.nonOutcome());
        assertEquals("100", ServesMeasure.percentText(measure.percent()));
        assertEquals("33.3", ServesMeasure.percentText(100.0 / 3));
        assertEquals(FloorStatus.Measured.class, FloorStatus.judge(measure, 60).getClass());
        assertEquals("at-or-above", FloorStatus.judge(measure, 60).status());
    }

    @Test
    void landingAnEntryUnblocksOnlyRowsWhoseEveryBlockerHasLanded() {
        String content = HEADER
                + "| T-A | landed | tooling | none | - | - | `abc1234` | a | entries/T-A.md |\n"
                + "| T-B | ready | tooling | none | - | T-A | - | b | entries/T-B.md |\n"
                + "| T-C | blocked | tooling | none | - | T-A; T-D | - | c | entries/T-C.md |\n"
                + "| T-D | running | tooling | none | - | - | - | d | entries/T-D.md |\n";

        assertEquals(List.of("T-B"), Unblocked.after(content, "T-A"));
    }

    @Test
    void backlogLinesAreDueWhenTheirGateOpens() {
        CoordPlan backlog = CoordPlan.parse("""
                ## Open items
                - [ ] later thing [due:2026-11-30]
                - [ ] after thing [after:T-A]
                - [ ] gone thing [after:T-NOPE]
                - [ ] future thing [due:2027-01-01]
                - [ ] no gate
                """);
        CoordPlan plan = plan("| T-A | landed | tooling | none | - | - | `abc1234` | a | entries/T-A.md |");

        BacklogDue.Report report = BacklogDue.of(backlog, plan, Set.of(), TODAY, OptionalInt.empty());

        assertEquals(5, report.openItems());
        assertEquals(3, report.due().size(), report.due().toString());
        assertTrue(report.due().get(0).reason().startsWith("due 2026-11-30"));
        assertEquals("T-A landed", report.due().get(1).reason());
        assertTrue(report.due().get(2).reason().contains("T-NOPE is in no table or the ledger"));
        String text = DispatchOrderFormat.backlogText(report, Path.of("kb/backlog.md"));
        assertTrue(text.contains("backlog: 3 due, holding 5 open items"), text);
    }
}
