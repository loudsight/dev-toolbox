package com.loudsight.syn.cli;

import com.loudsight.syn.core.SynConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(file, (date + "\t" + command.replaceAll("[\\t\\r\\n]", " ") + "\t" + exit + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException | RuntimeException ignored) {
            // best effort
        }
    }
}
