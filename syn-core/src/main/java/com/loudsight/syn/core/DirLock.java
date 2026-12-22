package com.loudsight.syn.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * A cross-process lock that is an atomically created directory: portable where {@code flock(1)} is
 * not (stock macOS has none). Many syn processes may find the head stale at once and only one
 * should rebuild it. A lock older than {@code staleAfter} was left by a killed process and is taken over.
 * A holder must therefore be done well within {@code staleAfter}.
 */
public final class DirLock implements AutoCloseable {

    private static final long POLL_MILLIS = 200;

    private final Path dir;

    private DirLock(Path dir) {
        this.dir = dir;
    }

    /** Blocks until the lock at {@code dir} is held. */
    public static DirLock acquire(Path dir, Duration staleAfter) {
        return acquire(dir, staleAfter, Files::getLastModifiedTime);
    }

    /** How a held lock's age is read; a test interleaves another process here. */
    @FunctionalInterface
    interface ModifiedTime {
        FileTime of(Path dir) throws IOException;
    }

    static DirLock acquire(Path dir, Duration staleAfter, ModifiedTime modifiedTime) {
        try {
            Files.createDirectories(Objects.requireNonNull(dir.getParent(), "a lock path needs a parent directory"));
            while (true) {
                try {
                    Files.createDirectory(dir);
                    return new DirLock(dir);
                } catch (FileAlreadyExistsException held) {
                    if (!isStale(dir, staleAfter, modifiedTime) || !removeStale(dir, staleAfter, modifiedTime)) {
                        Thread.sleep(POLL_MILLIS);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("could not lock " + dir, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted locking " + dir, e);
        }
    }

    /**
     * Removes a stale lock while holding a second one, and only after reading the age again: a waiter acting on an older
     * reading would delete the lock of whoever has taken over since.
     *
     * @return false when another process is doing the takeover
     */
    private static boolean removeStale(Path dir, Duration staleAfter, ModifiedTime modifiedTime) throws IOException {
        Path takeover = dir.resolveSibling(dir.getFileName() + ".takeover");
        try {
            Files.createDirectory(takeover);
        } catch (FileAlreadyExistsException busy) {
            // left by a process killed during a takeover
            if (isStale(takeover, staleAfter, Files::getLastModifiedTime)) {
                Files.deleteIfExists(takeover);
            }
            return false;
        }
        try {
            if (isStale(dir, staleAfter, modifiedTime)) {
                Files.deleteIfExists(dir);
            }
        } finally {
            Files.deleteIfExists(takeover);
        }
        return true;
    }

    /** A lock released since it was found is not stale: the next attempt to create it decides who has it. */
    private static boolean isStale(Path dir, Duration staleAfter, ModifiedTime modifiedTime) throws IOException {
        try {
            return modifiedTime.of(dir).toInstant().isBefore(ZonedDateTime.now(ZoneOffset.UTC).toInstant().minus(staleAfter));
        } catch (NoSuchFileException released) {
            return false;
        }
    }

    @Override
    public void close() {
        try {
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("could not release " + dir, e);
        }
    }
}
