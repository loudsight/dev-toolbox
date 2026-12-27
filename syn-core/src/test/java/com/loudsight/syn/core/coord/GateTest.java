package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class GateTest {

    @Test
    void releasesOnlyTheTimeGatesReached() {
        CoordPlan plan = CoordPlan.parse("""
                | id | status | blocked-by |
                |---|---|---|
                | T-A | ready | after 2026-12-23 19:00 ET; owner: ok |
                | T-B | ready | after 2026-12-23 19:00 ET |
                """);

        assertEquals(plan.lines(), Gate.release(plan, Instant.parse("2026-12-23T22:00:00Z")).lines());
        CoordPlan later = Gate.release(plan, Instant.parse("2026-12-24T00:30:00Z"));
        assertTrue(later.lines().get(2).contains("| owner: ok |"), later.lines().toString());
        assertTrue(later.lines().get(3).contains("| - |"), later.lines().toString());
    }
}
