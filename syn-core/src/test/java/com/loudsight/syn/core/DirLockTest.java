package com.loudsight.syn.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DirLockTest {

    @Test
    void holdsTheLockUntilClosed(@TempDir Path temp) {
        Path lock = temp.resolve("x.lock");
        try (DirLock _ = DirLock.acquire(lock, Duration.ofMinutes(5))) {
            assertTrue(Files.isDirectory(lock));
        }
        assertFalse(Files.exists(lock));
    }

    @Test
    void aSecondAcquirerWaitsForTheFirst(@TempDir Path temp) throws Exception {
        Path lock = temp.resolve("x.lock");
        DirLock first = DirLock.acquire(lock, Duration.ofMinutes(5));
        CompletableFuture<DirLock> second = CompletableFuture.supplyAsync(() -> DirLock.acquire(lock, Duration.ofMinutes(5)));
        try {
            Thread.sleep(500);
            assertFalse(second.isDone());
        } finally {
            first.close();
        }
        try (DirLock _ = second.get(5, TimeUnit.SECONDS)) {
            assertTrue(Files.isDirectory(lock));
        } catch (TimeoutException e) {
            throw new AssertionError("second acquirer never got the lock", e);
        }
    }

    @Test
    void aReleaseBetweenFindingTheLockAndReadingItsAgeIsNotAFailure(@TempDir Path temp) throws IOException {
        Path lock = temp.resolve("x.lock");
        Files.createDirectory(lock);

        try (DirLock _ = DirLock.acquire(lock, Duration.ofMinutes(5), dir -> {
            Files.delete(dir);
            return Files.getLastModifiedTime(dir);
        })) {
            assertTrue(Files.isDirectory(lock));
        }
    }

    @Test
    void aTakeoverDecidedOnAnOldReadingLeavesTheNewHolderItsLock(@TempDir Path temp) throws Exception {
        Path lock = temp.resolve("x.lock");
        createStaleLock(lock);
        AtomicReference<DirLock> winner = new AtomicReference<>();
        CountDownLatch takenOver = new CountDownLatch(1);
        CompletableFuture<DirLock> loser = CompletableFuture.supplyAsync(() -> DirLock.acquire(lock, Duration.ofMinutes(5), dir -> {
            FileTime read = Files.getLastModifiedTime(dir);
            if (winner.get() == null) {
                // another process takes the stale lock over after this one has read its age
                winner.set(DirLock.acquire(dir, Duration.ofMinutes(5)));
                takenOver.countDown();
            }
            return read;
        }));

        // the loser's thread may start late on a busy machine; "still waiting" means nothing until it has raced
        assertTrue(takenOver.await(30, TimeUnit.SECONDS), "the takeover never happened");
        try {
            assertThrows(TimeoutException.class, () -> loser.get(1, TimeUnit.SECONDS), "two holders at once");
        } finally {
            Objects.requireNonNull(winner.get()).close();
        }
        loser.get(5, TimeUnit.SECONDS).close();
        assertFalse(Files.exists(lock));
    }

    @Test
    void aLockLeftByAKilledProcessIsTakenOver(@TempDir Path temp) throws IOException {
        Path lock = temp.resolve("x.lock");
        createStaleLock(lock);

        try (DirLock _ = DirLock.acquire(lock, Duration.ofMinutes(5))) {
            assertTrue(Files.isDirectory(lock));
        }
    }

    @Test
    void aTakeoverAbandonedByAKilledProcessDoesNotBlockTheLock(@TempDir Path temp) throws IOException {
        Path lock = temp.resolve("x.lock");
        Path takeover = temp.resolve("x.lock.takeover");
        createStaleLock(lock);
        createStaleLock(takeover);

        try (DirLock _ = DirLock.acquire(lock, Duration.ofMinutes(5))) {
            assertFalse(Files.exists(takeover));
        }
    }

    private static void createStaleLock(Path lock) throws IOException {
        Files.createDirectory(lock);
        Files.setLastModifiedTime(lock, FileTime.from(ZonedDateTime.now(ZoneOffset.UTC).toInstant().minus(Duration.ofMinutes(10))));
    }
}
