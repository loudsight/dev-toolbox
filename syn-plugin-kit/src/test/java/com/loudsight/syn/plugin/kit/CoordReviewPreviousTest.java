package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.core.session.DigestRecord;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.io.TempDir;

class CoordReviewPreviousTest {

    private static final String LINE = "{\"type\":\"assistant\",\"timestamp\":\"2026-11-10T11:00:05.000Z\",\"message\":{\"id\":\"%s\","
            + "\"model\":\"claude-sonnet-5-5\",\"usage\":{\"input_tokens\":100,\"output_tokens\":10,\"cache_read_input_tokens\":0,"
            + "\"cache_creation_input_tokens\":0},\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}}\n";

    private static Instant now() {
        return ZonedDateTime.now(ZoneOffset.UTC).toInstant();
    }

    private static String line(String id) {
        return LINE.replace("%s", id);
    }

    /** A session with two workers whose newest file was last touched {@code ageMinutes} ago. */
    private static void session(Path projects, String id, long ageMinutes) throws IOException {
        Path subagents = Files.createDirectories(projects.resolve(id).resolve("subagents"));
        Path top = projects.resolve(id + ".jsonl");
        Files.writeString(top, "{}\n");
        List<Path> files = List.of(top, subagents.resolve("agent-a1.jsonl"), subagents.resolve("agent-a2.jsonl"));
        Files.writeString(files.get(1), line("m1"));
        Files.writeString(files.get(2), line("m2"));
        FileTime at = FileTime.from(now().minus(Duration.ofMinutes(ageMinutes)));
        for (Path file : files) {
            Files.setLastModifiedTime(file, at);
        }
        Files.setLastModifiedTime(subagents, at);
    }

    private static Path ledger(Path root) {
        return root.resolve(CoordReviewPrevious.LEDGER);
    }

    private static void ledgerRow(Path root, Instant at, String session) throws IOException {
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(ledger(root), at + "\t" + session + "\t2\t300\t220\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
    }

    /** The full diagnostic packet (--full): the pre-quiet behaviour these tests cover. */
    private static Result run(Path root, Path projects, boolean dryRun, String... extra) throws Exception {
        String[] args = new String[extra.length + 3];
        args[0] = "--full";
        args[1] = "--transcripts";
        args[2] = projects.toString();
        System.arraycopy(extra, 0, args, 3, extra.length);
        return Fixtures.run(Fixtures.review(), root, List.of(), dryRun, args);
    }

    /** The default review: only qualifying items reach the owner. */
    private static Result quiet(Path root, Path projects, boolean dryRun, String... extra) throws Exception {
        String[] args = new String[extra.length + 2];
        args[0] = "--transcripts";
        args[1] = projects.toString();
        System.arraycopy(extra, 0, args, 2, extra.length);
        return Fixtures.run(Fixtures.review(), root, List.of(), dryRun, args);
    }

    private static void settings(Path root, String properties) throws IOException {
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(root.resolve(".syn/config.properties"), properties);
    }

    /** The folder Claude Code would use under {@code home} for a session started in {@code startedIn}. */
    private static Path folder(Path home, Path startedIn) {
        return home.resolve(".claude/projects").resolve(startedIn.toString().replaceAll("[^A-Za-z0-9]", "-"));
    }

    @Test
    void findsSessionsStartedInEveryFolderOfTheRepository(@TempDir Path temp) throws Exception {
        Path workspace = temp.toRealPath().resolve("code");
        Path repo = workspace.resolve("repos").resolve("app");
        Files.createDirectories(repo.resolve(".syn"));
        Files.writeString(repo.resolve(".syn/config.properties"), "worktree.layout=repos\n");
        Cmd.of("git", "-C", repo.toString(), "init", "-q").capture().orThrow();
        Path home = temp.resolve("home");
        session(folder(home, repo), "inrepo00", 120);
        session(folder(home, workspace), "inworksp", 120);
        session(folder(home, workspace.resolve("wt/t1/repos/app")), "intree00", 120);
        session(folder(home, workspace.resolve("cloud")), "other000", 120);
        session(folder(home, workspace.resolve("wt/t2/repos/elsewhere")), "othertre", 120);

        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Result all;
        Result one;
        try {
            all = Fixtures.run(Fixtures.review(), repo, List.of(), true, "--full");
            one = Fixtures.run(Fixtures.review(), repo, List.of(), true, "--full", "--session", "inworksp", "--quiet-minutes", "0");
        } finally {
            System.setProperty("user.home", realHome);
        }

        assertEquals(ExitCodes.OK, all.exit(), all.stderr());
        assertTrue(all.stdout().startsWith("review packet: 3 sessions, 6 agents"), all.stdout());
        assertTrue(one.stdout().contains("session inworksp: weighted 300"), one.stdout() + one.stderr());
        assertTrue(one.stdout().contains("stop rule:"), one.stdout());
    }

    @Test
    void noQuietPeriodReviewsASessionWrittenAfterTheRunStarted(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "live0001", -1);

        Result result = run(root, projects, true, "--session", "live0001", "--quiet-minutes", "0");

        assertTrue(result.stdout().startsWith("review packet: 1 session"), result.stdout());
    }

    @Test
    void liveSessionIsSkipped(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "live0001", 2);

        Result result = run(root, projects, false);

        assertEquals(ExitCodes.OK, result.exit());
        assertTrue(result.stdout().contains("skip, nothing new (1 live session skipped)"), result.stdout());
        assertFalse(Files.exists(ledger(root)), "a skipped review writes no ledger row");
    }

    @Test
    void finishedSessionIsReviewedAndLedgered(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        Result result = run(root, projects, false);

        assertTrue(result.stdout().startsWith("review packet: 1 session, 2 agents, weighted 300 (raw 220)"), result.stdout());
        assertTrue(CoordReviewPrevious.reviewedIds(ledger(root)).contains("done0001"));
    }

    @Test
    void packetIsReprintedUntilTheOwnerVerdictIsRecorded(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        String first = run(root, projects, false).stdout();
        String second = run(root, projects, false).stdout();

        assertTrue(first.startsWith("review packet: 1 session"), first);
        assertTrue(second.startsWith("review packet: 1 session, 2 agents, weighted 300"), second);
        assertEquals(1, Files.readAllLines(ledger(root)).stream().filter(l -> l.contains("done0001")).count(), "no duplicate ledger row");

        Fixtures.run(Fixtures.review(), root, List.of(), false, "--record-decision", "accept", "--session", "done0001");
        String third = run(root, projects, false).stdout();

        assertTrue(third.contains("skip, "), third);
    }

    @Test
    void firstRunPersistsTheWorkerDigests(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        run(root, projects, false);
        run(root, projects, false);

        assertEquals(2, Files.readAllLines(root.resolve(DigestRecord.DEFAULT_FILE)).size());
    }

    @Test
    void dryRunPersistsNoDigests(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        run(root, projects, true);

        assertFalse(Files.exists(root.resolve(DigestRecord.DEFAULT_FILE)));
    }

    @Test
    void alreadyReviewedSessionIsSkipped(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        ledgerRow(root, now().minus(Duration.ofDays(8)), "done0001");

        Result result = run(root, projects, false);

        assertTrue(result.stdout().contains("skip, nothing new"), result.stdout());
        assertEquals(1, CoordReviewPrevious.reviewedIds(ledger(root)).size());
    }

    @Test
    void coversEverySessionSinceTheLastReviewNotOnlyTheNewest(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "old00001", 600);
        session(projects, "mid00001", 300);
        session(projects, "new00001", 120);
        session(projects, "seen0001", 700);
        ledgerRow(root, now().minus(Duration.ofDays(8)), "seen0001");

        Result result = run(root, projects, false);

        assertTrue(result.stdout().startsWith("review packet: 3 sessions, 6 agents, weighted 900"), result.stdout());
        assertEquals(java.util.Set.of("seen0001", "old00001", "mid00001", "new00001"), CoordReviewPrevious.reviewedIds(ledger(root)));
    }

    @Test
    void notDueWithinSevenDaysOfTheLastReview(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        ledgerRow(root, now().minus(Duration.ofDays(3)), "other001");

        Result result = run(root, projects, false);

        assertTrue(result.stdout().contains("skip, not due"), result.stdout());
        assertEquals(java.util.Set.of("other001"), CoordReviewPrevious.reviewedIds(ledger(root)));
    }

    @Test
    void dueAfterSevenDays(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        ledgerRow(root, now().minus(Duration.ofDays(7)).minus(Duration.ofMinutes(1)), "other001");

        Result result = run(root, projects, false);

        assertTrue(result.stdout().startsWith("review packet: 1 session"), result.stdout());
    }

    @Test
    void forceReviewsAdHocWhenNotDue(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        ledgerRow(root, now().minus(Duration.ofDays(1)), "other001");

        Result result = run(root, projects, false, "--force");

        assertTrue(result.stdout().startsWith("review packet: 1 session"), result.stdout());
    }

    @Test
    void forceStillSkipsALiveSession(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "live0001", 1);

        Result result = run(root, projects, false, "--force");

        assertTrue(result.stdout().contains("1 live session skipped"), result.stdout());
    }

    @Test
    void sessionOverrideReviewsThatSessionAgainIgnoringDueAndLedger(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        session(projects, "done0002", 120);
        ledgerRow(root, now(), "done0001");

        Result result = run(root, projects, false, "--session", "done0001");

        assertTrue(result.stdout().startsWith("review packet: 1 session, 2 agents"), result.stdout());
    }

    @Test
    void dryRunPrintsThePacketButWritesNoLedger(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        Result result = run(root, projects, true);

        assertTrue(result.stdout().startsWith("review packet: 1 session"), result.stdout());
        assertFalse(Files.exists(ledger(root)));
    }

    private static void config(Path root, String threshold) throws IOException {
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(root.resolve(".syn/config.properties"), "review.cost-threshold=" + threshold + "\n");
    }

    private static String record(String time, String tool, String input) {
        return "{\"type\":\"assistant\",\"timestamp\":\"" + time + "\",\"message\":{\"id\":\"c" + time + "\",\"content\":[{\"type\":\"tool_use\","
                + "\"name\":\"" + tool + "\",\"input\":" + input + "}]}}\n";
    }

    /** A coordinator transcript: bookkeeping at 10:00, a gap of 2h, then one real Bash call and one plan edit. */
    private static void coordinator(Path projects, String id) throws IOException {
        Path top = projects.resolve(id + ".jsonl");
        Files.writeString(top, record("2026-11-10T10:00:00.000Z", "Agent", "{}")
                + record("2026-11-10T10:10:00.000Z", "Bash", "{\"command\":\"scripts/syn worktree-land x\"}")
                + record("2026-11-10T12:10:00.000Z", "Bash", "{\"command\":\"mvn -o verify\"}")
                + record("2026-11-10T12:11:00.000Z", "Edit", "{\"file_path\":\"/x/kb/plans/coordinator-plan.md\"}"));
        Files.setLastModifiedTime(top, FileTime.from(now().minus(Duration.ofHours(2))));
    }

    /** The landed ledger as {@code coord-close-row} writes it; the closed rows are no longer in the plan. */
    private static void landedLedger(Path root, String rows) throws IOException {
        Path file = root.resolve("kb/plans/landed-ledger.tsv");
        Files.createDirectories(java.util.Objects.requireNonNull(file.getParent()));
        Files.writeString(file, "date\tentry\tsha\tserves\n" + rows);
    }

    @Test
    void thresholdUnsetFlagsNothingAndSaysSo(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("stop rule: review.cost-threshold unset, no session is flagged"), result.stdout());
        assertFalse(result.stdout().contains("OVER THRESHOLD"), result.stdout());
    }

    @Test
    void sessionOverTheThresholdIsFlagged(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        config(root, "250");

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("stop rule: 250 weighted/session, OVER THRESHOLD: done0001 300"), result.stdout());
    }

    @Test
    void sessionUnderTheThresholdIsNotFlagged(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        config(root, "300");

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("none over"), result.stdout());
        assertFalse(result.stdout().contains("OVER THRESHOLD"), result.stdout());
    }

    @Test
    void ratesDivideWeightedTokensByLandedRowsInThePeriod(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        coordinator(projects, "done0001");
        landedLedger(root, """
                2026-11-10\tT-A\tabc\t-
                2026-11-10\tT-B\tabd\t-
                2026-10-01\tT-C\tabe\t-
                2026-12-01\tT-E\tabf\t-
                2026-11-10\tT-F\taca\t-
                2026-11-10\tT-F\taca\treopened
                """);

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("rates: 2 landed rows in 2026-11-10..2026-11-10, 150 per landed row (weighted 300)"), result.stdout());
    }

    @Test
    void ratesSayWhenNoRowLandedOrNoLedger(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        coordinator(projects, "done0001");

        assertTrue(run(root, projects, true).stdout().contains("rates: landed ledger not found"));
        landedLedger(root, "2025-01-01\tT-A\tabc\t-\n");
        assertTrue(run(root, projects, true).stdout().contains("rates: no dated landed rows in 2026-11-10"));
        landedLedger(root, "not a ledger line\n");

        assertTrue(run(root, projects, true).stdout().contains("rates: landed ledger does not parse: line 2"));
    }

    @Test
    void ratesReadTheConfiguredLedger(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        coordinator(projects, "done0001");
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(root.resolve(".syn/config.properties"), "coord.ledger=other.tsv\n");
        Files.writeString(root.resolve("other.tsv"), "date\tentry\tsha\tserves\n2026-11-10\tT-A\tabc\t-\n");

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("rates: 1 landed rows in 2026-11-10..2026-11-10"), result.stdout());
    }

    @Test
    void flagsLineStartsWithClaimNoVerify(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("flags: claim-no-verify "), result.stdout());
    }

    private static String chained(String uuid, String parent, String content, String role) {
        return "{\"type\":\"" + role + "\",\"uuid\":\"" + uuid + "\",\"parentUuid\":\"" + parent
                + "\",\"timestamp\":\"2026-11-10T11:00:05.000Z\",\"message\":{\"content\":[" + content + "]}}\n";
    }

    @Test
    void aResumedWorkersClaimIsBackedByTheVerifyOfAnEarlierReviewedSession(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        session(projects, "done0002", 120);
        ledgerRow(root, now(), "done0001");
        String call = "{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"Bash\",\"input\":{\"command\":\"mvn -o ";
        String result = "{\"type\":\"tool_result\",\"tool_use_id\":\"t1\",\"content\":\"out\"}";
        String report = "{\"type\":\"tool_use\",\"id\":\"t2\",\"name\":\"Bash\",\"input\":{\"command\":\"git add pom.xml\"}},"
                + "{\"type\":\"text\",\"text\":\"verify: passed\"}";
        // ar verified before it was resumed; az only compiled.
        for (String[] worker : new String[][] {{"ar", "verify"}, {"az", "compile"}}) {
            String agent = worker[0];
            Files.writeString(projects.resolve("done0001/subagents/agent-" + agent + ".jsonl"),
                    chained(agent + "1", "", call + worker[1] + "\"}}", "assistant") + chained(agent + "2", agent + "1", result, "user"));
            Files.writeString(projects.resolve("done0002/subagents/agent-" + agent + ".jsonl"),
                    chained(agent + "3", agent + "2", report, "assistant"));
        }

        Result review = run(root, projects, true, "--session", "done0002", "--quiet-minutes", "0");

        assertTrue(review.stdout().contains("flags: claim-no-verify 1,"), review.stdout());
    }

    @Test
    void coordinatorMetricsCountIdleGapsAndNonBookkeepingCalls(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        coordinator(projects, "done0001");

        Result result = run(root, projects, true);

        assertTrue(result.stdout().contains("coordinator: 4 tool calls, 2 non-bookkeeping (50% bookkeeping; old split counting Agent dispatch as bookkeeping:"
                + " 1 non-bookkeeping, 75% bookkeeping), 1 idle gaps over 1h (2.0 h idle)"), result.stdout());
    }

    @Test
    void comparisonShowsOnlyTheLastThreeReviewsAndTheDelta(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(ledger(root), """
                2026-01-01T00:00:00Z\ts1\t2\t9000\t1
                2026-01-02T00:00:00Z\ts2\t2\t100\t1
                2026-01-03T00:00:00Z\ts3\t2\t200\t1
                2026-01-04T00:00:00Z\ts4\t2\t300\t1
                """);

        Result result = run(root, projects, true, "--force");

        assertTrue(result.stdout().contains("vs last 3 reviews (weighted/session, oldest first): 100, 200, 300; this 300 (+50% vs mean)"),
                result.stdout());
    }

    @Test
    void comparisonSaysWhenTheLedgerIsEmpty(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        assertTrue(run(root, projects, true).stdout().contains("vs prior reviews: none in the ledger"));
    }

    @Test
    void packetStaysWithinThirtyLinesAndShowsWeightedBeforeRaw(@TempDir Path root, @TempDir Path projects) throws Exception {
        for (int i = 0; i < 20; i++) {
            session(projects, String.format(Locale.ROOT, "sess%04d", i), 120 + i);
        }

        Result result = run(root, projects, true);

        long lines = result.stdout().lines().count();
        assertTrue(lines <= CoordReviewPrevious.MAX_LINES, lines + " lines");
        assertTrue(result.stdout().contains("... 14 more sessions"), result.stdout());
        assertTrue(result.stdout().lines().filter(l -> l.startsWith("top ")).count() == 5);
        String first = result.stdout().lines().findFirst().orElse("");
        assertTrue(first.indexOf("weighted") < first.indexOf("raw"), first);
    }

    @Test
    void nothingQualifyingIsAutoAcceptedWithNoPacketAndNothingPending(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        settings(root, "review.cost-threshold=1000\n");

        Result result = quiet(root, projects, false);

        assertEquals("coord-review-previous: auto-accept: nothing qualified (1 session, 2 agents, weighted 300)", result.stdout().strip());
        List<String> ledger = Files.readAllLines(ledger(root));
        assertTrue(ledger.stream().anyMatch(l -> l.contains("done0001") && l.endsWith("\taccepted")), ledger.toString());
        assertTrue(ledger.stream().anyMatch(l -> l.contains("done0001\tdecision\taccept\t" + CoordReviewPrevious.AUTO_NOTE)), ledger.toString());
        assertTrue(quiet(root, projects, false).stdout().contains("skip, "), "no pending packet is re-printed");
        assertEquals(2, Files.readAllLines(root.resolve(DigestRecord.DEFAULT_FILE)).size());
    }

    @Test
    void autoAcceptDryRunWritesNothing(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);

        Result result = quiet(root, projects, true);

        assertTrue(result.stdout().contains("would auto-accept: nothing qualified"), result.stdout());
        assertFalse(Files.exists(ledger(root)));
        assertFalse(Files.exists(root.resolve(DigestRecord.DEFAULT_FILE)));
    }

    @Test
    void sessionOverTheStopRuleQualifiesAndStaysPending(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        settings(root, "review.cost-threshold=250\n");

        Result result = quiet(root, projects, false);

        assertTrue(result.stdout().startsWith("owner review: 1 item over 1 session"), result.stdout());
        assertTrue(result.stdout().contains("stop rule: done0001 300 > 250 weighted; propose: "), result.stdout());
        assertTrue(result.stdout().lines().count() <= CoordReviewQualify.MAX_LINES);
        assertTrue(Files.readString(ledger(root)).contains("\tpending"));
        assertTrue(quiet(root, projects, false).stdout().startsWith("owner review:"), "re-raised until decided");
    }

    @Test
    void regressionOverTheFactorQualifiesWithTheNumber(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        Files.createDirectories(root.resolve(".syn"));
        Files.writeString(ledger(root), """
                2026-01-02T00:00:00Z\ts2\t2\t100\t1
                2026-01-03T00:00:00Z\ts3\t2\t100\t1
                """);

        Result result = quiet(root, projects, true, "--force");

        assertTrue(result.stdout().contains("regression: 300/session vs mean 100 of last 2 reviews (x3.0, limit x1.5); top done0001 300"), result.stdout());
    }

    @Test
    void regressionUnderTheConfiguredFactorIsAutoAccepted(@TempDir Path root, @TempDir Path projects) throws Exception {
        session(projects, "done0001", 120);
        settings(root, "review.regression-factor=4\n");
        Files.writeString(ledger(root), "2026-01-02T00:00:00Z\ts2\t2\t100\t1\n");

        Result result = quiet(root, projects, true, "--force");

        assertTrue(result.stdout().contains("would auto-accept"), result.stdout());
    }

    private static ObjectNode digest(String session, boolean claim, int denials, int hookBlocks) {
        ObjectNode node = JsonMapper.builder().build().createObjectNode();
        node.put("session", session);
        node.put("weighted", 100);
        node.put("claimWithoutVerify", claim);
        node.put("denials", denials);
        node.put("hookBlocks", hookBlocks);
        return node;
    }

    private static List<String> items(List<ObjectNode> digests) {
        return CoordReviewQualify.items(CoordReviewQualify.Settings.of(key -> null), digests, List.of());
    }

    @Test
    void claimWithoutVerifyQualifiesOnlyWhenTiedToRepeatedSessionsWithARule() {
        assertEquals(List.of(), items(List.of(digest("aaaaaaaa1", true, 0, 0), digest("bbbbbbbb1", true, 0, 0), digest("cccccccc1", false, 0, 0))));

        List<String> items = items(List.of(digest("aaaaaaaa1", true, 0, 0), digest("bbbbbbbb1", true, 0, 0), digest("cccccccc1", true, 0, 0)));

        assertEquals(1, items.size());
        assertTrue(items.getFirst().startsWith("claim-no-verify in 3 sessions (aaaaaaaa, bbbbbbbb, cccccccc); propose: "), items.getFirst());
    }

    @Test
    void denialsQualifyOnlyAboveTheMinimumInRepeatedSessions() {
        assertEquals(List.of(), items(List.of(digest("aaaaaaaa1", false, 4, 0), digest("bbbbbbbb1", false, 4, 0), digest("cccccccc1", false, 4, 0))));

        List<String> items = items(List.of(digest("aaaaaaaa1", false, 5, 0), digest("bbbbbbbb1", false, 9, 0), digest("cccccccc1", false, 5, 0)));

        assertEquals(1, items.size());
        assertTrue(items.getFirst().startsWith("denials >= 5 in 3 sessions"), items.getFirst());
    }

    @Test
    void packetWideCountersNeverQualifyAlone() {
        assertEquals(List.of(), items(List.of(digest("aaaaaaaa1", false, 0, 500), digest("bbbbbbbb1", false, 0, 500))));
    }
}
