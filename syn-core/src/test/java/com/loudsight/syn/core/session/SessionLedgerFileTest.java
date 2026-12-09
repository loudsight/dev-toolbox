package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class SessionLedgerFileTest {

    private static final String TRANSCRIPT = "{\"type\":\"user\",\"timestamp\":\"2026-11-06T10:00:00.000Z\",\"gitBranch\":\"main\","
            + "\"message\":{\"content\":\"go\"}}\n";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void recordsOnceAndNeverRewrites(@TempDir Path root) throws Exception {
        Path file = Files2.write(root.resolve("s1.jsonl"), TRANSCRIPT);
        Path ledger = root.resolve("reports/session-ledger.jsonl");

        boolean first = SessionLedger.record(file, ledger);
        boolean second = SessionLedger.record(file, ledger);

        List<String> lines = Files.readAllLines(ledger);
        assertTrue(first);
        assertFalse(second, "already in the ledger");
        assertEquals(1, lines.size(), "deduped by session id");
        assertEquals("s1", MAPPER.readTree(lines.get(0)).path("session").asString());
    }

    @Test
    void hookInputNamesTheTranscript() throws Exception {
        Path named = SessionLedger.hookTranscript(new ByteArrayInputStream("{\"transcript_path\":\"/t/a.jsonl\"}".getBytes(StandardCharsets.UTF_8)));
        Path none = SessionLedger.hookTranscript(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));

        assertEquals(Path.of("/t/a.jsonl"), named);
        assertNull(none);
        assertThrows(tools.jackson.core.JacksonException.class, () -> SessionLedger.hookTranscript(new ByteArrayInputStream("garbage".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void backfillHonoursTheWindowAndSkipsRecorded(@TempDir Path root) throws Exception {
        Path dir = root.resolve("projects");
        Path old = Files2.write(dir.resolve("old.jsonl"), TRANSCRIPT);
        Files2.write(dir.resolve("new.jsonl"), TRANSCRIPT);
        Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-10-01T12:00:00Z")));
        Path ledger = root.resolve("l.jsonl");

        int first = SessionLedger.backfill(dir, ledger, LocalDate.parse("2026-10-15"));
        int second = SessionLedger.backfill(dir, ledger, LocalDate.MIN);

        assertEquals(1, first);
        assertEquals(1, second, "only the old one is new");
        assertEquals(2, Files.readAllLines(ledger).size());
    }

    @Test
    void windowStartTakesDaysOrADateAndRejectsAnythingElse() {
        LocalDate today = LocalDate.parse("2026-10-21");

        assertEquals(LocalDate.MIN, SessionLedger.windowStart(null, today));
        assertEquals(LocalDate.parse("2026-10-14"), SessionLedger.windowStart("7d", today));
        assertEquals(LocalDate.parse("2026-10-01"), SessionLedger.windowStart(" 2026-10-01 ", today));
        assertThrows(IllegalArgumentException.class, () -> SessionLedger.windowStart("lately", today));
    }
}
