package com.loudsight.syn.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UsageLogTest {

    @Test
    void recordsNameAndExitCodeOnly(@TempDir Path root) throws Exception {
        UsageLog.record(root, "kb-check-links", 3);
        List<String> lines = Files.readAllLines(root.resolve(".syn/usage.tsv"));
        assertEquals(1, lines.size());
        String[] fields = lines.getFirst().split("\t", -1);
        assertEquals(3, fields.length);
        assertEquals("kb-check-links", fields[1]);
        assertEquals("3", fields[2]);
    }

    @Test
    void concurrentAppendsLoseNoLine(@TempDir Path root) throws Exception {
        Path file = root.resolve("usage.tsv");
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            IntStream.range(0, 400).forEach(i -> pool.execute(() -> UsageLog.append(file, LocalDate.parse("2026-12-21"), "cmd" + i % 7, i % 2)));
        }
        List<String> lines = Files.readAllLines(file);
        assertEquals(400, lines.size());
        assertTrue(lines.stream().allMatch(line -> line.matches("2026-12-21\tcmd\\d\t[01]")));
    }

    @Test
    void writeFailureIsSwallowed(@TempDir Path root) throws Exception {
        Path blocker = Files.writeString(root.resolve("file"), "x");
        assertDoesNotThrow(() -> UsageLog.append(blocker.resolve("usage.tsv"), LocalDate.parse("2026-12-21"), "cmd", 0));
        assertDoesNotThrow(() -> UsageLog.record(blocker.resolve("nowhere"), "cmd", 0));
    }
}
