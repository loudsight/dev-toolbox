package com.loudsight.scriptkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The other side of every check is flock(2) in a second process, taken through perl (on Linux and macOS alike). */
@Timeout(60)
class FlockTest {

    private static final String TRY_LOCK = "use Fcntl qw(:flock); open(my $f, '>>', $ARGV[0]) or die;"
            + " exit(flock($f, LOCK_EX | LOCK_NB) ? 0 : 1)";

    private static final String HOLD_LOCK = "use Fcntl qw(:flock); open(my $f, '>>', $ARGV[0]) or die;"
            + " flock($f, LOCK_EX) or die; $| = 1; print qq(locked\\n); <STDIN>";

    @Test
    void excludesAnotherProcessUntilClosed(@TempDir Path dir) {
        Path lock = dir.resolve("x.lock");
        boolean hasFlockCommand = Cmd.of("sh", "-c", "command -v flock").discardErr().capture().ok();
        try (Flock _ = Flock.acquire(lock)) {
            assertEquals(1, tryLock(lock));
            if (hasFlockCommand) {
                assertEquals(1, Cmd.of("flock", "-n", lock.toString(), "true").discardErr().capture().exitCode());
            }
        }
        assertEquals(0, tryLock(lock));
        if (hasFlockCommand) {
            assertEquals(0, Cmd.of("flock", "-n", lock.toString(), "true").discardErr().capture().exitCode());
        }
    }

    @Test
    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "Runs a fixed perl program on a temporary file.")
    void blocksWhileAnotherProcessHoldsTheLock(@TempDir Path dir) throws Exception {
        Path lock = dir.resolve("x.lock");
        Process holder = new ProcessBuilder(List.of("perl", "-e", HOLD_LOCK, lock.toString()))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try (BufferedReader out = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))) {
            assertEquals("locked", out.readLine());
            CompletableFuture<Flock> acquired = acquireInAnotherThread(lock);
            assertStillBlocked(acquired);
            holder.getOutputStream().close();
            acquired.get(10, TimeUnit.SECONDS).close();
        } finally {
            holder.destroyForcibly();
        }
    }

    @Test
    void aSecondAcquireInTheSameJvmBlocksWithoutDroppingTheFirst(@TempDir Path dir) throws Exception {
        Path lock = dir.resolve("x.lock");
        Path alias = Files.createSymbolicLink(dir.resolve("alias.lock"), lock);
        Flock first = Flock.acquire(lock);
        CompletableFuture<Flock> second;
        try (first) {
            second = acquireInAnotherThread(alias);
            assertStillBlocked(second);
            assertEquals(1, tryLock(lock));
        }
        try (Flock _ = second.get(10, TimeUnit.SECONDS)) {
            // Closing the first again must not release what the second now holds.
            first.close();
            assertEquals(1, tryLock(lock));
        }
        assertEquals(0, tryLock(lock));
    }

    @Test
    void needsTheFlockCommandOnLinuxAndWhereverItIsInstalled(@TempDir Path dir) throws IOException {
        String empty = Files.createDirectory(dir.resolve("empty")).toString();
        Path bin = Files.createDirectory(dir.resolve("bin"));
        Files.createFile(bin.resolve("flock"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));

        assertTrue(Flock.needsFlockCommand("Linux", empty));
        assertTrue(Flock.needsFlockCommand("Mac OS X", empty + File.pathSeparator + bin));
        assertFalse(Flock.needsFlockCommand("Mac OS X", empty));
    }

    private static void assertStillBlocked(CompletableFuture<Flock> acquired) {
        assertThrows(TimeoutException.class, () -> acquired.get(1, TimeUnit.SECONDS));
    }

    private static CompletableFuture<Flock> acquireInAnotherThread(Path lock) {
        return CompletableFuture.supplyAsync(() -> Flock.acquire(lock), task -> Thread.ofPlatform().daemon().start(task));
    }

    private static int tryLock(Path lock) {
        return Cmd.of("perl", "-e", TRY_LOCK, lock.toString()).capture().exitCode();
    }
}
