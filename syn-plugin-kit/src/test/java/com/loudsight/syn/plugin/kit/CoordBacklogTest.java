package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.spi.SynCommand;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synthetic plans only: the backlog commands {@code coord-add-item} and {@code coord-close-item}, and what {@code coord-next} shows of it. */
class CoordBacklogTest {

    private static final String TODAY = "2026-11-20";
    private static final String HEADER = """
            | id | status | class | serves | modules | blocked-by | sha | title | entry |
            |----|--------|-------|--------|---------|------------|-----|-------|-------|
            """;
    private static final String RUNNING =
            "| T-RUN | running | ops | obj-revenue | - | - | - | in flight | entries/T-RUN.md |\n";
    private static final String BLOCKED =
            "| T-DEP | ready | ops | obj-revenue | - | T-RUN | - | after the run | entries/T-DEP.md |\n";
    private static final String OWNER =
            "| T-OWN | blocked | ops | obj-revenue | - | owner: a key | - | waits | entries/T-OWN.md |\n";
    private static final String LAST =
            "| T-LAST | ready | ops | obj-revenue | - | - | - | tidy a \\| b | entries/T-LAST.md |\n";
    private static final String FIRST_ITEM = "- [ ] owner question: keep T-RUN? (coordinator; 2026-11-01)\n";
    private static final String LAST_ITEM = "- [ ] look at `the log` | later (worker; 2026-11-02)\n";
    private static final String PLAN = "# Coordinator plan\n\n## Open items\n" + FIRST_ITEM + LAST_ITEM + "\n"
            + HEADER + RUNNING + BLOCKED + OWNER + LAST + "\n## Owner decisions\n\n- keep this\n";

    @TempDir
    Path root;

    private Path plan;
    private Path backlog;

    @BeforeEach
    void aPlanWithEntryFiles() throws IOException {
        plan = Fixtures.write(root.resolve("plans/coordinator-plan.md"), PLAN);
        backlog = root.resolve("plans/coordinator-backlog.md");
        for (String id : List.of("T-RUN", "T-DEP", "T-OWN", "T-LAST")) {
            Fixtures.write(root.resolve("plans/entries/" + id + ".md"),
                    "# " + id + "\n\n## Goal\ng\n\n## Verification\nv\n\n## Next action\nnone (design)\n");
        }
    }

    private Result run(SynCommand command, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--plan", plan.toString(), "--today", TODAY));
        return Fixtures.run(command, root, all.toArray(String[]::new));
    }

    private static String text(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static String[] plus(List<String> args, String extra) {
        List<String> all = new ArrayList<>(args);
        all.add(extra);
        return all.toArray(String[]::new);
    }

    @Test
    void aNewItemGoesToTheBacklogUnlessItIsLive() throws Exception {
        Result later = run(new CoordAddItem(), "check the logs", "--source", "worker", "--apply");

        assertEquals(0, later.exit(), later.stderr());
        assertTrue(later.stdout().contains("open items 0 -> 1"), later.stdout());
        assertEquals(PLAN, text(plan));
        assertTrue(text(backlog).endsWith("## Open items\n- [ ] check the logs (worker; 2026-11-20)\n"),
                text(backlog));
        String backlogText = text(backlog);

        Result live = run(new CoordAddItem(), "[owner] pick one", "--live", "--apply");

        assertEquals(0, live.exit(), live.stderr());
        assertEquals(PLAN.replace(LAST_ITEM,
                LAST_ITEM + "- [ ] [owner] pick one (coordinator; 2026-11-20)\n"), text(plan));
        assertEquals(backlogText, text(backlog));
    }

    @Test
    void aLiveItemNeitherHandedOverNorAnOwnerQuestionIsRefused() throws Exception {
        for (String refused : List.of("check the logs", "owner: pick one", "[note] seen", "[waiting: until: later] x",
                "[waiting: owner: pick] then do", "quote `[owner]` only")) {
            Result result = run(new CoordAddItem(), refused, "--live", "--apply");

            assertEquals(1, result.exit(), refused + " " + result.stdout());
            assertTrue(result.stderr().contains("drop --live to add it to the backlog"), result.stderr());
            assertEquals(PLAN, text(plan));
            assertFalse(Files.exists(backlog), refused);
        }
    }

    @Test
    void aLiveItemMarkedHandedOverOrOwnerIsAdded() throws Exception {
        for (String accepted : List.of("[handed-over] do it", "[owner] pick")) {
            Result result = run(new CoordAddItem(), accepted, "--live", "--apply");

            assertEquals(0, result.exit(), accepted + " " + result.stderr());
            assertTrue(text(plan).contains("- [ ] " + accepted + " (coordinator; 2026-11-20)\n"), text(plan));
        }
    }

    @Test
    void aDryRunWritesNothing() throws Exception {
        Result result = run(new CoordAddItem(), "check the logs");

        assertEquals(0, result.exit(), result.stderr());
        assertTrue(result.stdout().contains("(dry run)"), result.stdout());
        assertEquals(PLAN, text(plan));
        assertFalse(Files.exists(backlog));
    }

    @Test
    void anItemThatCouldNeverSurfaceOrIsNotOneLineIsRefused() throws Exception {
        for (List<String> refused : List.of(List.of("two\nlines"), List.of("x", "--live", "--due", "2026-12-01"),
                List.of("x", "--due", "2026-11-19"), List.of("x", "--after", "T-NONE"))) {
            Result result = run(new CoordAddItem(), plus(refused, "--apply"));

            assertEquals(1, result.exit(), refused + " " + result.stdout());
            assertEquals(PLAN, text(plan));
            assertFalse(Files.exists(backlog), refused.toString());
        }
    }

    @Test
    void coordNextSurfacesOnlyTheDueBacklogLines() throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.dispatch.max=4\n");
        Result without = Fixtures.run(new CoordNext(), root, "--plan", plan.toString(), "--today", TODAY);
        assertFalse(without.stdout().contains("backlog"), without.stdout());
        assertEquals(0, run(new CoordAddItem(), "renew the thing", "--due", "2026-11-25", "--apply").exit());
        assertEquals(0, run(new CoordAddItem(), "much later", "--due", "2027-01-01", "--apply").exit());
        assertEquals(0, run(new CoordAddItem(), "follow the run", "--after", "T-RUN", "--apply").exit());
        assertEquals(0, run(new CoordAddItem(), "no gate", "--apply").exit());

        Result early = Fixtures.run(new CoordNext(), root, "--plan", plan.toString(), "--today", "2026-11-24");
        Files.writeString(plan, PLAN.replace("| running |", "| landed |"), StandardCharsets.UTF_8);
        Result due = Fixtures.run(new CoordNext(), root, "--plan", plan.toString(), "--today", "2026-11-25");
        Result json = Fixtures.runJson(new CoordNext(), root, "--plan", plan.toString(), "--today", "2026-11-25");

        assertTrue(early.stdout().contains("backlog due: none"), early.stdout());
        assertTrue(early.stdout().contains("backlog: 0 due, holding 4 open items and 0 rows"), early.stdout());
        assertTrue(due.stdout().contains("due 2026-11-25 | - [ ] renew the thing") || due.stdout()
                .contains("due 2026-11-25 | renew the thing"), due.stdout());
        assertTrue(due.stdout().contains("T-RUN landed"), due.stdout());
        assertTrue(due.stdout().contains("backlog: 2 due"), due.stdout());
        assertFalse(due.stdout().contains("much later"), due.stdout());
        assertFalse(due.stdout().contains("no gate"), due.stdout());
        JsonNode node = JsonMapper.builder().build().readTree(json.stdout()).path("backlog");
        assertEquals(2, node.path("due").size(), json.stdout());
    }

    @Test
    void closeItemWorksOnTheBacklog() throws Exception {
        assertEquals(0, run(new CoordAddItem(), "done soon", "--apply").exit());

        Result result = Fixtures.run(new CoordCloseItem(), root, "done soon", "--evidence", "seen", "--plan",
                backlog.toString(), "--today", TODAY, "--session", "s1", "--apply");

        assertEquals(0, result.exit(), result.stderr());
        assertFalse(text(backlog).contains("done soon"), text(backlog));
        assertTrue(text(root.resolve("plans/archive/coordinator-done.md")).contains("done soon"));
    }

    @Test
    void theCoordPlanSettingNamesThePlanWhenNoPlanOptionIsGiven() throws Exception {
        Path other = Fixtures.write(root.resolve("work/queue.md"), PLAN);
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.plan=work/queue.md\n");
        Fixtures.write(root.resolve("work/entries/T-RUN.md"), "# T-RUN\n");

        Result add = Fixtures.run(new CoordAddItem(), root, "[owner] pick one", "--live", "--today", TODAY, "--apply");
        Result close = Fixtures.run(new CoordCloseItem(), root, "owner question", "--evidence", "seen", "--today",
                TODAY, "--session", "s1", "--apply");

        assertEquals(0, add.exit(), add.stderr());
        assertEquals(0, close.exit(), close.stderr());
        assertTrue(text(other).contains("[owner] pick one"), text(other));
        assertFalse(text(other).contains("keep T-RUN?"), text(other));
        assertEquals(PLAN, text(plan));
        assertTrue(text(root.resolve("work/archive/coordinator-done.md")).contains("keep T-RUN?"));
    }

    @Test
    void aMalformedCoordSettingIsUsageNotACrash() throws Exception {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.dispatch.max=lots\n");

        Result add = Fixtures.run(new CoordAddItem(), root, "x", "--live", "--today", TODAY);
        Result close = Fixtures.run(new CoordCloseItem(), root, "owner question", "--evidence", "seen", "--today",
                TODAY, "--session", "s1");

        assertEquals(2, add.exit(), add.stderr());
        assertEquals(2, close.exit(), close.stderr());
        assertTrue(close.stderr().contains("malformed setting"), close.stderr());
    }

    @Test
    void commitKbCommitsTheBacklogFileAlone() throws Exception {
        Path kb = root.resolve("plans");
        git(kb, "init", "-q", "-b", "master");
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
        git(kb, "add", "coordinator-plan.md");
        git(kb, "commit", "-q", "-m", "plan");

        Result result = run(new CoordAddItem(), "check the logs", "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals("coordinator-backlog.md", git(kb, "show", "--name-only", "--format=", "HEAD"));
        assertEquals("", git(kb, "status", "--porcelain", "--", "coordinator-plan.md", "coordinator-backlog.md"));

        Files.writeString(backlog, text(backlog) + "\nedited\n", StandardCharsets.UTF_8);
        Result dirty = run(new CoordAddItem(), "later", "--apply");

        assertEquals(1, dirty.exit(), dirty.stdout());
        assertTrue(dirty.stderr().contains("uncommitted"), dirty.stderr());
    }

    /** The plan holds 2 Open items and 4 rows: 6 entries. */
    private void cap(int cap) throws IOException {
        Fixtures.write(root.resolve(".syn/config.properties"), "coord.backlog.cap=" + cap + "\n");
    }

    private Path latch() {
        return root.resolve("plans/backlog-cap.tsv");
    }

    @Test
    void addsAreFreeWhileTheBacklogHasNeverBeenBelowTheCap() throws Exception {
        cap(5);

        for (String item : List.of("one", "two")) {
            Result result = run(new CoordAddItem(), item, "--apply");

            assertEquals(0, result.exit(), result.stderr());
        }
        assertFalse(Files.exists(latch()));
    }

    @Test
    void onceBelowTheCapAnAddMayReachItButNotPassIt() throws Exception {
        cap(8);

        assertEquals(0, run(new CoordAddItem(), "seventh", "--apply").exit());
        assertEquals("date\tcount\n2026-11-20\t6\n", text(latch()));
        assertEquals(0, run(new CoordAddItem(), "eighth", "--apply").exit());
        String full = text(backlog);
        Result ninth = run(new CoordAddItem(), "ninth", "--apply");
        Result live = run(new CoordAddItem(), "[owner] ninth", "--live");

        assertEquals(1, ninth.exit(), ninth.stdout());
        assertTrue(ninth.stderr().contains("this add would leave 9 (cap 8"), ninth.stderr());
        assertTrue(ninth.stderr().contains("close or merge an item first"), ninth.stderr());
        assertEquals(1, live.exit(), live.stdout());
        assertEquals(full, text(backlog));
        assertEquals(PLAN, text(plan));
    }

    @Test
    void theRecordedStateRefusesWhenTheCountIsNoLongerBelowTheCap() throws Exception {
        cap(5);
        Fixtures.write(latch(), "date\tcount\n2026-11-01\t4\n");

        Result result = run(new CoordAddItem(), "one more", "--apply");

        assertEquals(1, result.exit(), result.stdout());
        assertFalse(Files.exists(backlog));
    }

    @Test
    void aDryRunRecordsNothing() throws Exception {
        cap(8);

        assertEquals(0, run(new CoordAddItem(), "seventh").exit());

        assertFalse(Files.exists(latch()));
    }

    @Test
    void commitKbCommitsTheRecordedStateWithTheItem() throws Exception {
        cap(8);
        Path kb = root.resolve("plans");
        git(kb, "init", "-q", "-b", "master");
        git(kb, "config", "user.name", "t");
        git(kb, "config", "user.email", "t@t");
        git(kb, "add", "coordinator-plan.md");
        git(kb, "commit", "-q", "-m", "plan");

        Result result = run(new CoordAddItem(), "seventh", "--apply", "--commit-kb");

        assertEquals(0, result.exit(), result.stderr());
        assertEquals("backlog-cap.tsv\ncoordinator-backlog.md", git(kb, "show", "--name-only", "--format=", "HEAD"));
    }

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        return Cmd.of(command).discardErr().capture().stdout().strip();
    }
}
