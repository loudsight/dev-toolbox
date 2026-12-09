package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordLogDecisionTest {

    private static Result log(Path root, String touches) throws Exception {
        return Fixtures.run(new CoordLogDecision(), root, "--id", "T-X", "--chose", "flag", "--because", "smaller correct change",
                "--flag-if", "wanted auto", "--touches", touches);
    }

    @Test
    void aReversibleDecisionIsLoggedUnreported(@TempDir Path root) throws Exception {
        Result result = log(root, "tooling");

        assertEquals(0, result.exit(), result.stderr());
        List<String> lines = Files.readAllLines(root.resolve("kb/reports/coordinator-decisions.tsv"));
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).endsWith("\tT-X\tflag\tsmaller correct change\twanted auto\ttooling\tn"), lines.get(0));
    }

    @Test
    void everyDefaultAskCategoryIsRefusedAndNothingIsWritten(@TempDir Path root) throws Exception {
        for (String category : List.of("deploy", "release", "data-delete", "credential", "money", "public-interface")) {
            Result result = log(root, category);

            assertEquals(4, result.exit(), category);
            assertTrue(result.stderr().contains("ASK THE OWNER"), result.stderr());
        }
        assertFalse(Files.exists(root.resolve("kb/reports/coordinator-decisions.tsv")));
    }

    @Test
    void anUnknownOrMissingCategoryIsRefused(@TempDir Path root) throws Exception {
        assertEquals(4, log(root, "misc").exit());
        assertEquals(4, Fixtures.run(new CoordLogDecision(), root, "--id", "T-X", "--chose", "a", "--because", "b",
                "--flag-if", "c").exit());
        assertFalse(Files.exists(root.resolve("kb/reports/coordinator-decisions.tsv")));
    }

    @Test
    void aBlankOrMultiLineFieldIsAUsageError(@TempDir Path root) throws Exception {
        Result result = Fixtures.run(new CoordLogDecision(), root, "--id", "T-X", "--chose", "a\nb", "--because", "b",
                "--flag-if", "c", "--touches", "code");

        assertEquals(2, result.exit());
        assertFalse(Files.exists(root.resolve("kb/reports/coordinator-decisions.tsv")));
    }

    @Test
    void showNewListsUnreportedRowsAndMarkReportsThemOnce(@TempDir Path root) throws Exception {
        log(root, "docs");
        log(root, "code");

        Result first = Fixtures.run(new CoordLogDecision(), root, "--show-new", "--mark");
        Result second = Fixtures.run(new CoordLogDecision(), root, "--show-new");

        assertEquals(2, first.stdout().lines().count(), first.stdout());
        assertEquals("", second.stdout());
        log(root, "plan");
        assertEquals(1, Fixtures.run(new CoordLogDecision(), root, "--show-new").stdout().lines().count());
    }

    @Test
    void aDryRunWritesNothing(@TempDir Path root) throws Exception {
        Result result = Fixtures.run(new CoordLogDecision(), root, List.of(), true, "--id", "T-X", "--chose", "a",
                "--because", "b", "--flag-if", "c", "--touches", "code");

        assertEquals(0, result.exit());
        assertFalse(Files.exists(root.resolve("kb/reports/coordinator-decisions.tsv")));
    }

    @Test
    void aCategoryNamedInTheAskSettingIsRefusedEvenWhenReversible(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.decision.ask=docs, hosting\n");

        Result reversible = log(root, "docs");
        Result named = log(root, "hosting");
        Result other = log(root, "tooling");

        assertEquals(4, reversible.exit());
        assertTrue(reversible.stderr().contains("ASK THE OWNER"), reversible.stderr());
        assertEquals(4, named.exit());
        assertEquals(0, other.exit(), other.stderr());
        assertEquals(1, Files.readAllLines(root.resolve("kb/reports/coordinator-decisions.tsv")).size());
    }

    @Test
    void theDecisionsSettingMovesTheLog(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.decisions=notes/decisions.tsv\n");

        assertEquals(0, log(root, "code").exit());

        assertTrue(Files.exists(root.resolve("notes/decisions.tsv")));
        assertFalse(Files.exists(root.resolve("kb/reports/coordinator-decisions.tsv")));
        assertEquals(1, Fixtures.run(new CoordLogDecision(), root, "--show-new").stdout().lines().count());
    }

    @Test
    void aMalformedAskSettingIsAUsageError(@TempDir Path root) throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.decision.ask=Not Valid!\n");

        Result result = log(root, "code");

        assertEquals(2, result.exit());
        assertTrue(result.stderr().contains("coord.decision.ask"), result.stderr());
    }
}
