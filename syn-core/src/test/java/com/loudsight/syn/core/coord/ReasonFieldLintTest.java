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
            | id | status | sha | entry |
            |---|---|---|---|
            | T-A | ready | - | entries/T-A.md |
            | T-B | ready | - | entries/T-B.md |
            | T-C | ready | - | entries/T-C.md |
            """;

    private static List<Finding> lint(Path plans, CoordSettings settings) throws IOException {
        Files.createDirectories(plans.resolve("entries"));
        entry(plans, "T-A", "reviewer: none");
        entry(plans, "T-B", "reviewer: none (nothing to review)");
        entry(plans, "T-C", "auditor: none");
        return CoordPlanLint.lint(CoordPlan.parse(PLAN), new Stub(settings), plans);
    }

    private static void entry(Path plans, String id, String nextAction) throws IOException {
        Files.writeString(plans.resolve("entries/" + id + ".md"),
                "# " + id + "\n\n## Goal\n\ng\n\n## Verify\n\nv\n\n## Next action\n\n" + nextAction + "\n\n## Why\n\nw\n");
    }

    private record Stub(CoordSettings settings) implements CoordPlanLint.Environment {

        @Override
        public boolean hasRepo() {
            return false;
        }

        @Override
        public boolean commitExists(String sha) {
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
    void noFieldIsCheckedByDefault(@TempDir Path plans) throws IOException {
        assertEquals(List.of(), codes(lint(plans, CoordSettings.defaults())));
    }

    @Test
    void theNamedFieldNeedsItsReasonAndNoOtherFieldIs(@TempDir Path plans) throws IOException {
        List<Finding> findings = lint(plans, field("reviewer"));

        assertEquals(List.of("reviewer-reason-missing"), codes(findings), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("T-A"), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("reviewer: none (<one-line reason>)"), findings.toString());
    }

    @Test
    void anotherFieldNameChecksThatField(@TempDir Path plans) throws IOException {
        List<Finding> findings = lint(plans, field("auditor"));

        assertEquals(List.of("auditor-reason-missing"), codes(findings), findings.toString());
        assertEquals(true, findings.get(0).detail().contains("T-C"), findings.toString());
    }
}
