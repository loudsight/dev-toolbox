package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoordReviewDecisionTest {

    private static Path ledger(Path root) {
        return root.resolve(CoordReviewPrevious.LEDGER);
    }

    private static void seed(Path root) throws IOException {
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(ledger(root), "2026-11-01T00:00:00Z\tabc12345\t2\t300\t220\n2026-11-01T00:00:00Z\tabd12345\t2\t300\t220\n");
    }

    private static Result run(Path root, boolean dryRun, String... args) throws Exception {
        return Fixtures.run(new CoordReviewPrevious(), root, List.of(), dryRun, args);
    }

    @Test
    void recordsADecisionRowForALedgeredSessionPrefix(@TempDir Path root) throws Exception {
        seed(root);

        Result result = run(root, false, "--record-decision", "Accept", "--session", "abc", "--note", "useful\tone");

        assertEquals(ExitCodes.OK, result.exit());
        List<String> lines = Files.readAllLines(ledger(root));
        String row = lines.getLast();
        assertTrue(row.endsWith("\tabc12345\tdecision\taccept\tuseful one"), row);
        assertEquals(3, lines.size());
    }

    @Test
    void decisionRowIsNotAReview(@TempDir Path root) throws Exception {
        seed(root);
        run(root, false, "--record-decision", "reject", "--session", "abc12345");

        assertEquals(java.util.Set.of("abc12345", "abd12345"), CoordReviewPrevious.reviewedIds(ledger(root)));
    }

    @Test
    void decisionRowDoesNotResetTheDueClock(@TempDir Path root, @TempDir Path projects) throws Exception {
        seed(root);
        run(root, false, "--record-decision", "accept", "--session", "abc12345");
        Path subagents = Files.createDirectories(projects.resolve("new00001").resolve("subagents"));
        Files.writeString(projects.resolve("new00001.jsonl"), "{}\n");
        Files.writeString(subagents.resolve("agent-a1.jsonl"), "{}\n");
        java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.from(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).toInstant().minusSeconds(7200));
        for (Path file : List.of(projects.resolve("new00001.jsonl"), subagents.resolve("agent-a1.jsonl"), subagents)) {
            Files.setLastModifiedTime(file, old);
        }

        Result result = Fixtures.run(new CoordReviewPrevious(), root, List.of(), true, "--transcripts", projects.toString());

        assertTrue(result.stdout().startsWith("review packet: 1 session"), result.stdout());
    }

    @Test
    void refusesAnUnknownAmbiguousOrMissingSessionAndABadVerdict(@TempDir Path root) throws Exception {
        seed(root);

        assertEquals(ExitCodes.FAILURE, run(root, false, "--record-decision", "accept", "--session", "zzz").exit());
        assertEquals(ExitCodes.FAILURE, run(root, false, "--record-decision", "accept", "--session", "ab").exit());
        assertEquals(ExitCodes.FAILURE, run(root, false, "--record-decision", "accept").exit());
        assertEquals(ExitCodes.FAILURE, run(root, false, "--record-decision", "maybe", "--session", "abc").exit());
        assertEquals(2, Files.readAllLines(ledger(root)).size());
    }

    @Test
    void dryRunWritesNothing(@TempDir Path root) throws Exception {
        seed(root);

        Result result = run(root, true, "--record-decision", "accept", "--session", "abc");

        assertTrue(result.stdout().contains("recorded accept for abc12345"), result.stdout());
        assertEquals(2, Files.readAllLines(ledger(root)).size());
    }

    @Test
    void reviewerAgentIsProposeOnlyWithBashAndReadOnly() throws Exception {
        Path agent = Path.of("").toAbsolutePath();
        while (agent != null && !Files.exists(agent.resolve(".claude/agents/worker-reviewer.md"))) {
            agent = agent.getParent();
        }
        assertFalse(agent == null, "worker-reviewer.md not found above the module");
        String text = Files.readString(agent.resolve(".claude/agents/worker-reviewer.md"));
        assertTrue(text.contains("tools: Bash, Read\n"), text);
        assertTrue(text.contains("model: sonnet\n"), text);
        assertTrue(text.contains("none found"), text);
        assertTrue(text.contains("never add"), text);
    }
}
