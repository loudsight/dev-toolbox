package com.loudsight.syn.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.loudsight.syn.core.session.SessionUsage.Usage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionUsageTest {

    private static String call(String id, int input, int created, int read, int output) {
        return "{\"type\":\"assistant\",\"message\":{\"id\":\"" + id + "\",\"usage\":{\"input_tokens\":" + input
                + ",\"cache_creation_input_tokens\":" + created + ",\"cache_read_input_tokens\":" + read
                + ",\"output_tokens\":" + output + "}}}\n";
    }

    @Test
    void countsAResponseOnceAndRanksByCacheRead(@TempDir Path root) throws Exception {
        Path dir = root.resolve("projects");
        Files2.write(dir.resolve("aaaaaaaa-1.jsonl"), call("m1", 10, 100, 1000, 5) + call("m1", 10, 100, 1000, 5)
                + call("m2", 10, 0, 3000, 7) + "not json \"usage\"\n{\"type\":\"user\"}\n");
        Files2.write(dir.resolve("bbbbbbbb-2.jsonl"), call("x1", 1, 1, 1_500_000, 1));

        List<Usage> sessions = SessionUsage.report(dir, LocalDate.MIN);

        assertEquals(2, sessions.size());
        assertEquals("bbbbbbbb-2", sessions.get(0).session(), "most cache-read first");
        Usage first = sessions.get(1);
        assertEquals(2, first.calls(), "m1 repeated per content block counts once");
        assertEquals(4000, first.cacheRead());
        assertEquals(12, first.output());
        assertEquals(3010, first.peakContext());
        assertTrue(SessionUsage.format(first).matches("aaaaaaaa +2 .*"), SessionUsage.format(first));
        assertTrue(SessionUsage.format(first).contains("4k"), SessionUsage.format(first));
        assertTrue(SessionUsage.format(sessions.get(0)).contains("1.5M"), SessionUsage.format(sessions.get(0)));
    }

    @Test
    void sinceKeepsOnlyRecentTranscripts(@TempDir Path root) throws Exception {
        Path dir = root.resolve("projects");
        Path old = Files2.write(dir.resolve("oldoldol-1.jsonl"), call("o1", 1, 1, 10, 1));
        Path recent = Files2.write(dir.resolve("recent01-2.jsonl"), call("r1", 1, 1, 10, 1));
        Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-10-01T12:00:00Z")));
        Files.setLastModifiedTime(recent, FileTime.from(Instant.parse("2026-10-20T12:00:00Z")));

        List<Usage> byDate = SessionUsage.report(dir, SessionLedger.windowStart("2026-10-15", LocalDate.parse("2026-10-21")));
        List<Usage> byDays = SessionUsage.report(dir, SessionLedger.windowStart("2d", LocalDate.parse("2026-10-21")));

        assertEquals(List.of("recent01-2"), byDate.stream().map(Usage::session).toList());
        assertEquals(List.of("recent01-2"), byDays.stream().map(Usage::session).toList());
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> SessionLedger.windowStart("lately", LocalDate.parse("2026-10-21")));
        assertTrue(String.valueOf(bad.getMessage()).contains("--since must be like"), bad.getMessage());
    }
}
