package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The settings a repo sets to name its own plan, decision log, branch and next-action reason field. */
class CoordSettingsTest {

    private static CoordSettings with(Map<String, String> values) {
        return CoordSettings.of(key -> Optional.ofNullable(values.get(key)));
    }

    @Test
    void thePlanAndDecisionLogPathsDefaultAndAreOverridable() {
        assertEquals("kb/plans/coordinator-plan.md", CoordSettings.defaults().plan());
        assertEquals("kb/reports/coordinator-decisions.tsv", CoordSettings.defaults().decisions());

        CoordSettings own = with(Map.of(CoordSettings.PLAN, "docs/work/plan.md", CoordSettings.DECISIONS, "docs/work/decisions.tsv"));

        assertEquals("docs/work/plan.md", own.plan());
        assertEquals("docs/work/decisions.tsv", own.decisions());
    }

    @Test
    void theBranchDefaultsToMasterAndFollowsTheWorktreeSetting() {
        assertEquals("master", CoordSettings.defaults().branch());
        assertEquals("main", with(Map.of(CoordSettings.BRANCH, "main")).branch());
    }

    @Test
    void theReasonFieldIsOffByDefaultAndNamedWhenSet() {
        assertTrue(CoordSettings.defaults().reasonField().isEmpty());
        assertEquals("reviewer", with(Map.of(CoordSettings.REASON_FIELD, "reviewer")).reasonField().orElseThrow());
    }

    @Test
    void aReasonFieldThatIsNotAWordIsMalformedAndNamesItsKey() {
        CoordSettings.Malformed malformed = assertThrows(CoordSettings.Malformed.class,
                () -> with(Map.of(CoordSettings.REASON_FIELD, "two words")));

        assertTrue(String.valueOf(malformed.getMessage()).startsWith(CoordSettings.REASON_FIELD), malformed.getMessage());
    }
}
