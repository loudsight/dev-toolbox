package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** The pure plan edits: one inserted line, one closed Open item. */
class PlanEditTest {

    private static final String PLAN = "# Plan\n## Open items\n- [ ] first thing (2026-01-01)\n- [ ] second thing\nend";

    @Test
    void anInsertedLineKeepsEveryOtherByteAndIsRecognisedAsOnlyThat() {
        CoordPlan plan = CoordPlan.parse(PLAN);

        PlanInsert insert = PlanInsert.after(plan, 3, "- [ ] new");

        assertEquals("# Plan\n## Open items\n- [ ] first thing (2026-01-01)\n- [ ] new\n- [ ] second thing\nend",
                insert.content());
        assertEquals(4, insert.line());
        assertTrue(insert.onlyInserted(PLAN));
        assertFalse(insert.onlyInserted("# Plan\n"));
    }

    @Test
    void aLineAddedAfterTheUnterminatedLastLineGetsTheTerminatorInFront() {
        PlanInsert insert = PlanInsert.after(CoordPlan.parse(PLAN), 5, "tail");

        assertEquals(PLAN + "\ntail", insert.content());
        assertTrue(insert.onlyInserted(PLAN));
    }

    @Test
    void closingAnOpenItemByTextRemovesOnlyItsLineAndRestatesItWithEvidence() {
        CoordItemClose.Outcome outcome = CoordItemClose.close(CoordPlan.parse(PLAN), "second", "shown by a test",
                LocalDate.of(2026, 2, 3));

        assertEquals("# Plan\n## Open items\n- [ ] first thing (2026-01-01)\nend", outcome.content());
        assertEquals("- second thing | evidence: shown by a test (closed 2026-02-03)", outcome.archiveLine());
        assertEquals(4, outcome.line());
    }

    @Test
    void anAmbiguousKeyOrBlankEvidenceIsRefused() {
        CoordPlan plan = CoordPlan.parse(PLAN);

        assertThrows(CoordRowClose.Refusal.class, () -> CoordItemClose.close(plan, "thing", "x", LocalDate.of(2026, 2, 3)));
        assertThrows(CoordRowClose.Refusal.class, () -> CoordItemClose.close(plan, "first", " ", LocalDate.of(2026, 2, 3)));
    }
}
