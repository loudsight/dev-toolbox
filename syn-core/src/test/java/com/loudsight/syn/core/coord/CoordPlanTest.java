package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class CoordPlanTest {

    /** Line 1 ends in CRLF and the last line has no terminator; both must survive the round trip. */
    private static final String PLAN = """
            # Title\r

            **Handover 2026-11-15 (state).**
            ## Open items
            - [ ] one (2026-11-14)
            - [x] two (2026-11-15)

            | id | status | sha |
            |---|---|---|
            | T1 | landed | `abc1234` |
            | T2 | `a|b` and \\| | - |
            trailing text without newline\
            """;

    @Test
    void rendersByteForByteIncludingCrlfAndNoFinalNewline() {
        assertTrue(PLAN.startsWith("# Title\r\n") && !PLAN.endsWith("\n"), "fixture shape");
        assertEquals(PLAN, CoordPlan.parse(PLAN).render());
    }

    @Test
    void findsTheHandoverOpenItemsAndTable() {
        CoordPlan plan = CoordPlan.parse(PLAN);

        assertEquals(3, plan.handoverLine());
        List<CoordPlan.OpenItem> items = plan.openItems();
        assertEquals(2, items.size());
        assertEquals(5, items.get(0).line());
        assertFalse(items.get(0).ticked());
        assertTrue(items.get(1).ticked());

        CoordPlan.Table table = plan.table().orElseThrow();
        assertEquals(List.of("id", "status", "sha"), table.header());
        assertEquals(2, table.rows().size());
        assertEquals(10, table.rows().get(0).line());
        assertEquals("`abc1234`", table.rows().get(0).cell(table, "sha").orElseThrow());
        assertEquals(List.of("T2", "`a|b` and \\|", "-"), table.rows().get(1).cells());
    }

    @Test
    void aPlanWithoutHandoverOrTableHasNeither() {
        CoordPlan plan = CoordPlan.parse("# Title\n\nText.\n");

        assertEquals(0, plan.handoverLine());
        assertTrue(plan.table().isEmpty());
        assertTrue(plan.openItems().isEmpty());
    }
}
