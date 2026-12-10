package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The stale-wording lint names the repo's own branch, not a fixed one. */
class CoordRowCloseLintTest {

    @Test
    void theNotPushedWordingNamesTheBranchGiven() {
        CoordPlan plan = CoordPlan.parse("## Open items\n- [ ] T-X abc1234 is not pushed (note; 2026-12-01)\n");

        List<String> found = CoordRowClose.lint(plan, "T-X", List.of("abc1234"), true, false, "main");

        assertEquals(List.of("line 2 says not pushed; the sha is on origin/main"), found);
    }
}
