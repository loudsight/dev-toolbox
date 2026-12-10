package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The landed ledger on disk: its path ({@code coord.ledger} under the repo root), the bytes first read (none when the
 * file is missing) and a compare-and-swap append that creates the file with its header when it was missing. Never
 * removes or rewrites a line.
 */
public final class LedgerFile {

    private final Path file;
    private final boolean exists;
    private final byte[] bytes;
    private final LandedLedger ledger;

    private LedgerFile(Path file, boolean exists, byte[] bytes, LandedLedger ledger) {
        this.file = file;
        this.exists = exists;
        this.bytes = bytes.clone();
        this.ledger = ledger;
    }

    /** The ledger path: {@code coord.ledger} resolved under {@code root}. */
    public static Path path(Path root, CoordSettings settings) {
        return root.resolve(settings.ledger()).toAbsolutePath().normalize();
    }

    /**
     * The ids of the entries the ledger at {@code coord.ledger} counts as landed; empty when it is missing or does not
     * parse (a reading command that must name the defect reads the ledger itself).
     */
    public static Set<String> landedIds(Path root, CoordSettings settings) {
        try {
            return read(path(root, settings)).ledger().landed().stream().map(LandedLedger.Line::entry)
                    .collect(Collectors.toUnmodifiableSet());
        } catch (LandedLedger.Malformed e) {
            return Set.of();
        }
    }

    /** Reads {@code file}; a missing file is an empty ledger. Throws {@link LandedLedger.Malformed}. */
    public static LedgerFile read(Path file) {
        if (!Files.isRegularFile(file)) {
            return new LedgerFile(file, false, new byte[0], LandedLedger.EMPTY);
        }
        byte[] bytes = bytes(file);
        LandedLedger parsed = LandedLedger.parse(new String(bytes, StandardCharsets.UTF_8));
        return new LedgerFile(file, true, bytes, parsed);
    }

    public Path path() {
        return file;
    }

    public boolean exists() {
        return exists;
    }

    public LandedLedger ledger() {
        return ledger;
    }

    /** Appends {@code line} only when the file still holds the bytes first read (or is still missing). */
    public void appendIfUnchanged(LandedLedger.Line line) {
        boolean missingNow = !Files.isRegularFile(file);
        boolean unchanged = exists ? !missingNow && Arrays.equals(bytes(file), bytes) : missingNow;
        if (!unchanged) {
            throw new CoordRowClose.Refusal(file + " changed since it was read; nothing written, run again");
        }
        String before = bytes.length == 0 ? LandedLedger.HEADER + "\n"
                : new String(bytes, StandardCharsets.UTF_8);
        String separator = before.endsWith("\n") ? "" : "\n";
        write(before + separator + line.render() + "\n");
    }

    private void write(String text) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
