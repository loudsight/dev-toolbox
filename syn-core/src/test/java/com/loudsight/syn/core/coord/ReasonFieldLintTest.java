package com.loudsight.syn.core.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.loudsight.syn.core.coord.CoordPlanLint.Finding;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The next-action reason field is a setting: off by default, named by {@code coord.reason-field}. */
class ReasonFieldLintTest {

    private static final String PLAN = """
            ## Open items

            ## Tasks
            | id | goal | tree | status | sha | verify | next action |
            |---|---|---|---|---|---|---|
            | T-A | a | - | ready | - | mvn | reviewer: none |
            | T-B | b | - | ready | - | mvn | reviewer: none (nothing to review) |
            | T-C | c | - | ready | - | mvn | auditor: none |
            """;

    private record Stub(CoordSettings settings) implements CoordPlanLint.Environment {

        @Override
        public boolean hasRepo() {
            return false;
        }

        @Override
        public boolean commitExists(String sha) {
            return true;
        }

        @Override
        public boolean treeExists(String tree) {
            return true;
        }
    }

    private static CoordSettings field(String name) {
        return CoordSettings.of(key -> CoordSettings.REASON_FIELD.equals(key) ? Optional.of(name) : Optional.empty());
    }

    private static List<String> codes(List<Finding> findings) {
        return findings.stream().map(Finding::code).toList();
    }

    @Test
    void noFieldIsCheckedByDefault() {
        assertEquals(List.of(), codes(CoordPlanLint.lint(CoordPlan.parse(PLAN), new Stub(CoordSettings.defaults()))));
    }

    @Test
    void theNamedFieldNeedsItsReasonAndNoOtherFieldIs() {
        List<Finding> findings = CoordPlanLint.lint(CoordPlan.parse(PLAN), new Stub(field("reviewer")));

        assertEquals(List.of("reviewer-reason-missing"), codes(findings), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("T-A"), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("reviewer: none (<one-line reason>)"), findings.toString());
    }

    @Test
    void anotherFieldNameChecksThatField() {
        List<Finding> findings = CoordPlanLint.lint(CoordPlan.parse(PLAN), new Stub(field("auditor")));

        assertEquals(List.of("auditor-reason-missing"), codes(findings), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("T-C"), findings.toString());
    }

    @Test
    void aPointerEntryFileIsCheckedForTheNamedFieldOnly(@TempDir Path plans) throws IOException {
        Files.createDirectories(plans.resolve("entries"));
        Files.writeString(plans.resolve("entries/T-P.md"), """
                # T-P

                ## Goal

                g

                ## Verify

                v

                ## Next action

                reviewer: none

                ## Why

                w
                """);
        CoordPlan pointer = CoordPlan.parse("""
                ## Open items

                | id | status | sha | entry |
                |---|---|---|---|
                | T-P | ready | - | entries/T-P.md |
                """);

        assertEquals(true, codes(CoordPlanLint.lint(pointer, new Stub(field("reviewer")), plans)).contains("reviewer-reason-missing"));
        assertEquals(false, codes(CoordPlanLint.lint(pointer, new Stub(CoordSettings.defaults()), plans))
                .contains("reviewer-reason-missing"));
    }
}
