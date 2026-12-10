package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.session.SessionWorkflows.Candidate;
import com.loudsight.syn.core.session.SessionWorkflows.Ledger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionWorkflowsTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-10-17");
    private static final Pattern HOST = java.util.Objects.requireNonNull(SessionWorkflows.remoteHost("deploy.example.test"));
    private static final Ledger EMPTY = new Ledger(Map.of(), null, List.of());

    private static String bash(String command, String date, boolean sidechain) {
        return "{\"type\":\"assistant\",\"isSidechain\":" + sidechain + ",\"timestamp\":\"" + date + "T10:00:00Z\",\"message\":{\"content\":"
                + "[{\"type\":\"tool_use\",\"name\":\"Bash\",\"input\":{\"command\":\"" + command.replace("\"", "\\\"") + "\"}}]}}\n";
    }

    /** Three sessions repeat mvn|grep this week; two repeat ssh> docker logs|grep; exploration and old calls are noise. */
    private static Path transcripts(Path root) throws Exception {
        Path dir = root.resolve("projects");
        for (String session : List.of("a", "b", "c")) {
            Files2.write(dir.resolve(session + ".jsonl"), bash("source env.sh && mvn -o verify -f x/pom.xml 2>&1 | grep -E 'ERROR|BUILD'", "2026-10-15", false)
                    + bash("sed -n 1,20p A.java; grep -n foo B.java", "2026-10-15", false)
                    + bash("scripts/syn deploy-run --env dev | tail -3", "2026-10-15", false)
                    + bash("git add a && git commit -m x", "2026-09-01", false)
                    + "not json \"Bash\"\n"
                    + (session.equals("c") ? "" : bash("ssh ci@deploy.example.test 'docker logs x | grep ERR'", "2026-10-16", false))
                    + bash("git push && docker ps", "2026-10-16", true));
        }
        return dir;
    }

    @Test
    void shapesAPipelineAndLeavesOutWhatIsNotAWorkflow() {
        assertEquals("mvn|grep", SessionWorkflows.shape("source env.sh && mvn -o verify -f p | grep BUILD", HOST));
        assertEquals("git push|git status", SessionWorkflows.shape("git -C kb push origin master; git status -sb", HOST));
        assertEquals("ssh> docker logs|grep", SessionWorkflows.shape("ssh -A ci@deploy.example.test \"docker logs x | grep E\"", HOST));
        assertEquals("git push", SessionWorkflows.programs("FOO=1 git push origin master").getFirst());
        assertNull(SessionWorkflows.shape("sed -n 1,9p a; grep -n x b", HOST), "reading is exploration");
        assertNull(SessionWorkflows.shape("ls", HOST), "one program is not a workflow");
        assertEquals("cat|mvn|grep", SessionWorkflows.shape("cat > A.java <<'EOF'\npackage x;\nimport y;\nclass A {}\nEOF\nmvn -o verify | grep BUILD", HOST),
                "a here-document body is data, not programs");
        assertEquals("mvn|grep", SessionWorkflows.shape("mvn verify 2>&1 | grep -E \"ERROR|BUILD|violation\" | grep -v 'a|b'", HOST),
                "pipes inside a quoted pattern are not a pipeline");
        assertNull(SessionWorkflows.shape("scripts/syn catalog x | head", HOST), "already a syn command");
        assertNull(SessionWorkflows.shape("python3 - <<'EOF'\nprint(1)\nEOF", HOST), "inline programs are judged elsewhere");
    }

    @Test
    void aRemoteHostIsOnlyRecognisedWhenConfigured() {
        String call = "ssh ci@deploy.example.test 'docker logs x | grep E'";

        assertEquals("ssh> docker logs|grep", SessionWorkflows.shape(call, SessionWorkflows.remoteHost("deploy.example.test")));
        assertEquals("ssh", SessionWorkflows.programs(call).getFirst());
        assertNull(SessionWorkflows.shape(call, null), "with no host configured the quoted remote command is one program");
        assertNull(SessionWorkflows.shape(call, SessionWorkflows.remoteHost("other.example.test")));
        assertNull(SessionWorkflows.remoteHost(" "));
    }

    @Test
    void listsShapesRepeatedInEnoughSessionsSinceTheWindowStart(@TempDir Path root) throws Exception {
        LocalDate from = SessionWorkflows.windowStart(null, EMPTY, TODAY);
        List<Candidate> found = SessionWorkflows.mine(transcripts(root), from, EMPTY, 2, false, HOST);
        String text = SessionWorkflows.human(found, from, "the ledger", "mine");

        assertEquals(LocalDate.parse("2026-10-10"), from, "default window is 7 days");
        assertTrue(text.contains("  3 sessions    3 calls  mvn|grep"), text);
        assertTrue(text.contains("  2 sessions    2 calls  ssh> docker logs|grep"), text);
        assertFalse(text.contains("git add"), "older than the window");
        assertFalse(text.contains("git push"), "a subagent's call is not counted");
        assertFalse(text.contains("sed"), text);
    }

    @Test
    void theLedgerHidesDecidedShapesAndSetsTheWindowAndDueDate(@TempDir Path root) throws Exception {
        Path dir = transcripts(root);
        Path file = root.resolve(".syn/workflow-ledger.tsv");

        SessionWorkflows.write(file, SessionWorkflows.rewrite(SessionWorkflows.readLedger(file), "mvn|grep",
                "built:build-verify-modules", "summary tool", false, TODAY, "mine"));
        SessionWorkflows.write(file, SessionWorkflows.rewrite(SessionWorkflows.readLedger(file), null, null, "", true, TODAY, "mine"));
        Ledger ledger = SessionWorkflows.readLedger(file);

        String text = Files.readString(file);
        assertTrue(text.contains("mvn|grep\tbuilt:build-verify-modules\t2026-10-17\tsummary tool"), text);
        assertTrue(text.contains("reviewed\t2026-10-17"), text);
        assertFalse(SessionWorkflows.due(ledger, TODAY), "reviewed today, so not due");
        assertTrue(SessionWorkflows.due(ledger, TODAY.plusDays(7)));
        assertTrue(SessionWorkflows.due(EMPTY, TODAY), "never reviewed");
        assertEquals(LocalDate.parse("2026-10-17"), SessionWorkflows.windowStart(null, ledger, TODAY), "the window starts at the last review");
        List<Candidate> listed = SessionWorkflows.mine(dir, LocalDate.parse("2026-10-01"), ledger, 2, false, HOST);
        List<Candidate> everything = SessionWorkflows.mine(dir, LocalDate.parse("2026-10-10"), ledger, 2, true, HOST);
        assertFalse(listed.stream().anyMatch(c -> c.shape().equals("mvn|grep")), "decided shapes are hidden");
        assertTrue(listed.stream().anyMatch(c -> c.shape().equals("ssh> docker logs|grep")));
        assertTrue(everything.stream().anyMatch(c -> c.decided().equals("built:build-verify-modules")));
    }

    @Test
    void reRecordingReplacesAndIgnoreNeedsAReason() {
        Ledger first = new Ledger(Map.of(), null, SessionWorkflows.rewrite(EMPTY, "a|b", "covered:logs-fetch-host", "", false, TODAY, "mine"));

        assertThrows(IllegalArgumentException.class, () -> SessionWorkflows.rewrite(first, "a|b", "ignore", "", false, TODAY, "mine"));
        assertThrows(IllegalArgumentException.class, () -> SessionWorkflows.rewrite(first, "a|b", "maybe", "", false, TODAY, "mine"));
        List<String> lines = SessionWorkflows.rewrite(first, "a|b", "ignore", "one-off migrations", false, TODAY, "mine");

        assertFalse(String.join("\n", lines).contains("covered:logs-fetch-host"), lines.toString());
        assertTrue(lines.contains("a|b\tignore\t2026-10-17\tone-off migrations"), lines.toString());
    }

    @Test
    void sayWhenThereIsNothingNewAndRejectABadWindow(@TempDir Path root) throws Exception {
        LocalDate from = SessionWorkflows.windowStart(null, EMPTY, TODAY);
        List<Candidate> none = SessionWorkflows.mine(transcripts(root), from, EMPTY, 9, false, HOST);

        assertTrue(SessionWorkflows.human(none, from, "the ledger", "mine").startsWith("No new repeated workflows since 2026-10-10"));
        assertThrows(IllegalArgumentException.class, () -> SessionWorkflows.windowStart("last tuesday", EMPTY, TODAY));
    }
}
