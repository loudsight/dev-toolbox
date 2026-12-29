package com.loudsight.syn.plugin.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.scriptkit.Cmd;
import com.loudsight.syn.plugin.kit.Fixtures.Result;
import com.loudsight.syn.spi.ExitCodes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionCleanScratchTest {

    private static final String OVER = "11111111-1111-1111-1111-111111111111";
    private static final String UNREVIEWED = "22222222-2222-2222-2222-222222222222";
    private static final String LIVE = "33333333-3333-3333-3333-333333333333";
    private static final String DELETED = "44444444-4444-4444-4444-444444444444";
    private static final String PENDING = "55555555-5555-5555-5555-555555555555";

    @TempDir
    Path base;

    private Path repo;
    private Path home;
    private Path temp;

    @BeforeEach
    void machine() throws IOException {
        repo = Files.createDirectories(base.resolve("repo"));
        home = Files.createDirectories(base.resolve("claude"));
        temp = Files.createDirectories(base.resolve("claude-501"));
        Files.createDirectories(home.resolve("sessions"));
        for (String id : List.of(OVER, UNREVIEWED, LIVE, PENDING)) {
            transcript(id, "{\"type\":\"user\"}");
        }
        register(LIVE);
        Fixtures.write(repo.resolve(CoordReviewPrevious.LEDGER), "2026-01-01T00:00:00Z\t" + OVER + "\t0\t0\t0\taccepted\n"
                + "2026-01-01T00:00:00Z\t" + LIVE + "\t0\t0\t0\taccepted\n2026-01-01T00:00:00Z\t" + PENDING + "\t0\t0\t0\tpending\n");
    }

    private void transcript(String id, String... records) throws IOException {
        Fixtures.write(home.resolve("projects/-work/" + id + ".jsonl"), String.join("\n", records) + "\n");
    }

    private void register(String id) throws IOException {
        Fixtures.write(home.resolve("sessions/1.json"), "{\"pid\":" + ProcessHandle.current().pid() + ",\"sessionId\":\"" + id + "\",\"cwd\":\"/\"}");
    }

    private Path session(String id) throws IOException {
        Path dir = temp.resolve("-work/" + id);
        Fixtures.write(dir.resolve("tasks/out.log"), "output");
        return dir;
    }

    private Path numbered(String number) throws IOException {
        Path dir = temp.resolve("s/" + number);
        Fixtures.write(dir.resolve("scratchpad/notes.txt"), "notes");
        return dir;
    }

    private static String environment(Path folder) {
        return "{\"type\":\"attachment\",\"attachment\":{\"type\":\"environment\",\"snapshot\":{\"scratchpadDirectory\":\"" + folder.resolve("scratchpad")
                + "\"}}}";
    }

    private Result clean(String... extra) throws Exception {
        SessionCleanScratch command = new SessionCleanScratch();
        command.clock = () -> SessionStore.utcNow().plus(Duration.ofHours(2));
        command.currentSession = () -> null;
        command.claudeDir = home;
        command.tempDir = temp;
        return Fixtures.run(command, repo, extra);
    }

    @Test
    void aDryRunDeletesNothingAndReportsSizes() throws Exception {
        Path over = session(OVER);
        Path scratch = numbered("7");
        transcript(OVER, environment(scratch));

        Result result = clean();

        assertEquals(ExitCodes.OK, result.exit());
        assertTrue(result.stdout().contains("would delete 2 folders ("), result.stdout());
        assertTrue(Files.exists(over));
        assertFalse(Files.exists(scratch.resolve(SessionScratch.OWNERS_FILE)));
    }

    @Test
    void sizesAreWhatTheFilesOccupyOnDiskNotTheirApparentLength() throws Exception {
        Path over = session(OVER);
        try (var sparse = new java.io.RandomAccessFile(over.resolve("tasks/sparse").toFile(), "rw")) {
            sparse.setLength(512L * 1024 * 1024);
        }

        long bytes = SessionScratch.weigh(over).bytes();

        assertTrue(bytes >= 1024 && bytes < 16L * 1024 * 1024, "on-disk size: " + bytes);
    }

    @Test
    void onlyFinishedAndDeadSessionsAreRemoved() throws Exception {
        Path over = session(OVER);
        Path unreviewed = session(UNREVIEWED);
        Path live = session(LIVE);
        Path deleted = session(DELETED);
        Path pending = session(PENDING);

        Result result = clean("--apply");

        assertEquals(ExitCodes.OK, result.exit(), result.stderr());
        assertFalse(Files.exists(over), result.stdout());
        assertFalse(Files.exists(deleted), result.stdout());
        assertTrue(Files.exists(unreviewed), result.stdout());
        assertTrue(Files.exists(live), result.stdout());
        assertTrue(Files.exists(pending), result.stdout());
    }

    @Test
    void aClosesSessionTrailerCountsAsFinished() throws Exception {
        Cmd.of("git", "init", "-q").dir(repo).capture();
        Cmd.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "core.hooksPath=/dev/null", "commit", "-q", "--allow-empty", "-m",
                "close\n\nCloses-session: " + UNREVIEWED).dir(repo).capture();
        Path closed = session(UNREVIEWED);

        clean("--apply");

        assertFalse(Files.exists(closed));
    }

    @Test
    void theCurrentAndTheRecentlyWrittenAreKept() throws Exception {
        Path current = session(OVER);
        SessionCleanScratch command = new SessionCleanScratch();
        command.claudeDir = home;
        command.tempDir = temp;
        command.currentSession = () -> OVER;
        command.clock = () -> SessionStore.utcNow().plus(Duration.ofHours(2));
        command.apply = true;
        Fixtures.run(command, repo);
        assertTrue(Files.exists(current));

        command.currentSession = () -> null;
        command.clock = SessionStore::utcNow;
        Fixtures.run(command, repo);
        assertTrue(Files.exists(current));
    }

    @Test
    void aNumberedFolderBelongsToTheSessionWhoseEnvironmentNamesItNotToOneThatMentionsIt() throws Exception {
        Path mine = numbered("1");
        Path theirs = numbered("2");
        Path unknown = numbered("3");
        transcript(OVER, environment(mine), "{\"type\":\"user\",\"text\":\"scratchpadDirectory " + theirs + "/scratchpad " + unknown + "\"}");
        transcript(UNREVIEWED, environment(theirs));

        clean("--apply");

        assertFalse(Files.exists(mine));
        assertTrue(Files.exists(theirs));
        assertTrue(Files.exists(unknown));
    }

    @Test
    void theRecordedOwnerOutlivesADeletedTranscript() throws Exception {
        Path scratch = numbered("9");
        transcript(UNREVIEWED, environment(scratch));
        clean("--apply");
        assertTrue(Files.exists(scratch.resolve(SessionScratch.OWNERS_FILE)));

        Files.delete(home.resolve("projects/-work/" + UNREVIEWED + ".jsonl"));
        clean("--apply");

        assertFalse(Files.exists(scratch));
    }

    @Test
    void symlinksAreNeitherFollowedNorTakenForSessionFolders() throws Exception {
        Path outside = base.resolve("outside");
        Fixtures.write(outside.resolve("precious.txt"), "keep");
        Path over = session(OVER);
        Files.createSymbolicLink(over.resolve("tasks/link"), outside);
        Path linked = temp.resolve("-work/" + DELETED);
        Files.createSymbolicLink(linked, outside);

        clean("--apply");

        assertFalse(Files.exists(over));
        assertTrue(Files.isSymbolicLink(linked));
        assertTrue(Files.exists(outside.resolve("precious.txt")));
    }

    @Test
    void nothingIsDeletedWhenRunningOrExistingSessionsCannotBeKnown() throws Exception {
        Path deleted = session(DELETED);
        Fixtures.write(home.resolve("sessions/2.json"), "{half");
        assertEquals(ExitCodes.FAILURE, clean("--apply").exit());
        assertTrue(Files.exists(deleted));

        Files.delete(home.resolve("sessions/2.json"));
        for (String id : List.of(OVER, UNREVIEWED, LIVE, PENDING)) {
            Files.delete(home.resolve("projects/-work/" + id + ".jsonl"));
        }
        assertEquals(ExitCodes.FAILURE, clean("--apply").exit());
        assertTrue(Files.exists(deleted));
    }

    @Test
    void aRealReviewVerdictRunsTheCleanupAndADryRunDoesNot() throws Exception {
        List<Path> runs = new java.util.ArrayList<>();
        CoordReviewPrevious review = new CoordReviewPrevious();
        review.cleanup = context -> runs.add(context.repoRoot());
        String[] verdict = {"--record-decision", "accept", "--session", PENDING};

        Fixtures.run(review, repo, List.of(), true, verdict);
        assertEquals(List.of(), runs);
        Fixtures.run(review, repo, List.of(), false, verdict);
        assertEquals(List.of(repo), runs);
    }
}
