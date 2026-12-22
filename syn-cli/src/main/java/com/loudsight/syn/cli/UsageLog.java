package com.loudsight.syn.cli;

import com.loudsight.syn.core.DirLock;
import com.loudsight.syn.core.SynConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * syn's own usage counter: one {@code date, command, exit code} line per invocation, appended to the untracked file named by
 * {@code syn.usage.file} (default {@code .syn/usage.tsv}) so unused commands can be found and retired. Only the command name is
 * written, never an argument. The line goes out in a single append (below the size at which appends interleave), so concurrent
 * invocations lose nothing; any failure is swallowed, because counting must never fail or delay a command.
 */
final class UsageLog {

    static final String DEFAULT_FILE = ".syn/usage.tsv";

    /** A lock this old was left by a killed process: every holder has it for milliseconds. */
    private static final Duration LOCK_STALE_AFTER = Duration.ofSeconds(10);

    private UsageLog() {
    }

    static void record(Path repoRoot, String command, int exit) {
        try {
            Path file = SynConfig.load(repoRoot).path("syn.usage.file").orElse(repoRoot.resolve(DEFAULT_FILE));
            append(file, LocalDate.now(ZoneOffset.UTC), command, exit);
        } catch (RuntimeException | LinkageError ignored) {
            // best effort
        }
    }

    static void append(Path file, LocalDate date, String command, int exit) {
        try {
            byte[] line = (date + "\t" + command.replaceAll("[\\t\\r\\n]", " ") + "\t" + exit + "\n").getBytes(StandardCharsets.UTF_8);
            // the compaction of this file takes the same lock, so it never removes a file that is open here; acquire makes the parent
            try (DirLock _ = DirLock.acquire(file.toAbsolutePath().resolveSibling(file.getFileName() + ".lock"), LOCK_STALE_AFTER)) {
                Files.write(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (java.io.IOException | RuntimeException ignored) {
            // best effort
        }
    }
}
