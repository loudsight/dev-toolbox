package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The decision log's verdicts, driven by the {@code coord.decision.ask} setting, and its row format. */
class DecisionLogTest {

    private static CoordSettings with(Map<String, String> values) {
        return CoordSettings.of(key -> Optional.ofNullable(values.get(key)));
    }

    @Test
    void theDefaultAskSetIsNeutralAndRefusesWhatItNames() {
        Set<String> ask = CoordSettings.defaults().decisionAsk();

        assertEquals(Set.copyOf(CoordSettings.DEFAULT_DECISION_ASK), ask);
        for (String category : CoordSettings.DEFAULT_DECISION_ASK) {
            assertEquals(DecisionLog.Verdict.ASK, DecisionLog.verdict(category, ask), category);
        }
        assertEquals(DecisionLog.Verdict.LOG, DecisionLog.verdict("code", ask));
        assertEquals(DecisionLog.Verdict.UNKNOWN, DecisionLog.verdict("misc", ask));
    }

    @Test
    void aRepoNamesItsOwnAskCategoriesAndThoseReplaceTheDefault() {
        Set<String> ask = with(Map.of(CoordSettings.DECISION_ASK, "dns, billing")).decisionAsk();

        assertEquals(Set.of("dns", "billing"), ask);
        assertEquals(DecisionLog.Verdict.ASK, DecisionLog.verdict("billing", ask));
        assertEquals(DecisionLog.Verdict.UNKNOWN, DecisionLog.verdict("deploy", ask));
    }

    @Test
    void aReversibleCategoryTheRepoListsIsAskedNotLogged() {
        Set<String> ask = with(Map.of(CoordSettings.DECISION_ASK, "docs")).decisionAsk();

        assertEquals(DecisionLog.Verdict.ASK, DecisionLog.verdict("docs", ask));
        assertEquals(DecisionLog.Verdict.LOG, DecisionLog.verdict("code", ask));
    }

    @Test
    void anAskListThatIsNotLowercaseWordsIsMalformedAndNamesItsKey() {
        CoordSettings.Malformed malformed = assertThrows(CoordSettings.Malformed.class,
                () -> with(Map.of(CoordSettings.DECISION_ASK, "dns,,Bad Word")));

        assertTrue(String.valueOf(malformed.getMessage()).startsWith(CoordSettings.DECISION_ASK), malformed.getMessage());
    }

    @Test
    void aRowIsTabSeparatedAndUnreportedAndMarkReportedFlipsOnlyThose() {
        String row = DecisionLog.row("2026-01-02", "T-X", "flag", "smaller change", "wanted auto", "tooling").orElseThrow();

        assertEquals("2026-01-02\tT-X\tflag\tsmaller change\twanted auto\ttooling\tn", row);
        List<String> lines = List.of(row, "2026-01-01\tT-Y\ta\tb\tc\tcode\ty");
        assertEquals(List.of(row), DecisionLog.unreported(lines));
        assertEquals(List.of(row.substring(0, row.length() - 1) + "y", lines.get(1)), DecisionLog.markReported(lines));
    }

    @Test
    void aBlankOrMultiLineFieldGivesNoRow() {
        assertTrue(DecisionLog.row("2026-01-02", "T-X", "a\nb", "b", "c", "code").isEmpty());
        assertTrue(DecisionLog.row("2026-01-02", "T-X", " ", "b", "c", "code").isEmpty());
        assertTrue(DecisionLog.row("2026-01-02", "T-X", "a\tb", "b", "c", "code").isEmpty());
    }
}
