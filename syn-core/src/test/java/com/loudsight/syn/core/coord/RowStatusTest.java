package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RowStatusTest {

    @Test
    void aVerifyingRowIsLiveAndInFlightAndAnUnknownWordIsNeither() {
        assertTrue(CoordPlanLint.STATUSES.contains("verifying"));
        assertTrue(EntryRow.LIVE.contains("verifying"));
        assertTrue(RowStatus.inFlight("verifying"));
        assertFalse(RowStatus.inFlight("held"));
        assertFalse(RowStatus.finished("held"));
        assertEquals(7, EntryRow.LIVE.size());
    }
}
