package com.loudsight.scriptkit;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * An exclusive {@code flock(2)} lock on a file, shared with shell scripts that take the same lock
 * with {@code flock}. Java's own {@code FileChannel.lock()} uses fcntl record locks, which on Linux
 * do NOT exclude flock locks - so a Java script and a shell script "sharing" a lock file that way
 * would run concurrently.
 *
 * <p>The lock is held by a child {@code flock <file> sh -c 'echo locked; read x'}: it prints once
 * it holds the lock, then waits on stdin. Closing this releases it; if the JVM dies instead, the
 * child sees end-of-input, exits, and the kernel drops the lock with it.
 *
 * <p>Off Linux with no {@code flock} command on the PATH (stock macOS), it is a {@link FileChannel}
 * lock instead: macOS makes that fcntl lock and a flock(2) lock on the same file exclude each other.
 * An fcntl lock belongs to the process and is dropped when ANY of its descriptors for the file is
 * closed, so threads of one JVM queue here before opening the file, and other code in the JVM must
 * not open and close the lock file while it is held.
 */
@SuppressFBWarnings(
        value = "COMMAND_INJECTION",
        justification = "Runs the fixed flock command on a lock-file path chosen by the repo's own scripts.")
public final class Flock implements AutoCloseable {

    /** One permit per lock file (by file identity, so that aliases share it) for the channel lock. */
    private static final Map<Object, Semaphore> IN_JVM = new ConcurrentHashMap<>();

    private final Runnable release;

    private Flock(Runnable release) {
        this.release = release;
    }

    /** Blocks until the lock on {@code file} is held. */
    public static Flock acquire(Path file) {
        return needsFlockCommand(System.getProperty("os.name"), Env.get("PATH").orElse(""))
                ? commandLock(file)
                : channelLock(file);
    }

    static boolean needsFlockCommand(String osName, String searchPath) {
        return osName.startsWith("Linux") || Pattern.compile(File.pathSeparator, Pattern.LITERAL).splitAsStream(searchPath)
                .anyMatch(directory -> !directory.isEmpty() && Files.isExecutable(Path.of(directory, "flock")));
    }

    private static Flock commandLock(Path file) {
        try {
            Process holder = new ProcessBuilder(List.of("flock", file.toString(), "sh", "-c", "echo locked; read x"))
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            String line;
            // Only the one "locked" line is ever written; closing our end does not touch the lock.
            try (BufferedReader out = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))) {
                line = out.readLine();
            }
            if (!"locked".equals(line)) {
                holder.destroyForcibly();
                throw new IllegalStateException("could not lock " + file + " (flock exited " + holder.waitFor() + ")");
            }
            return new Flock(() -> stop(holder));
        } catch (IOException e) {
            throw new UncheckedIOException("could not run flock for " + file, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted locking " + file, e);
        }
    }

    private static void stop(Process holder) {
        try {
            holder.getOutputStream().close();
            if (!holder.waitFor(5, TimeUnit.SECONDS)) {
                holder.destroyForcibly();
            }
        } catch (IOException e) {
            holder.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            holder.destroyForcibly();
        }
    }

    private static Flock channelLock(Path file) {
        try {
            Semaphore permit = IN_JVM.computeIfAbsent(identity(file), ignored -> new Semaphore(1));
            permit.acquireUninterruptibly();
            FileChannel channel = null;
            boolean locked = false;
            try {
                channel = FileChannel.open(file, StandardOpenOption.WRITE);
                channel.lock();
                locked = true;
                return new Flock(releaseOnce(channel, permit, file));
            } finally {
                if (!locked) {
                    closeThenRelease(channel, permit);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("could not lock " + file, e);
        }
    }

    /** Creates the file if need be and names it without opening it, which would drop a held fcntl lock on close. */
    private static Object identity(Path file) throws IOException {
        try {
            Files.createFile(file);
        } catch (FileAlreadyExistsException ignored) {
            // The usual case: the lock file stays between runs.
        }
        Object key = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
        return Objects.requireNonNullElse(key, file.toRealPath());
    }

    /** A second close must not hand out a second permit. */
    private static Runnable releaseOnce(FileChannel channel, Semaphore permit, Path file) {
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    closeThenRelease(channel, permit);
                } catch (IOException e) {
                    throw new UncheckedIOException("could not release " + file, e);
                }
            }
        };
    }

    /** Closing the channel releases its lock; only then is the next thread of this JVM let in. */
    private static void closeThenRelease(@Nullable FileChannel channel, Semaphore permit) throws IOException {
        try {
            if (channel != null) {
                channel.close();
            }
        } finally {
            permit.release();
        }
    }

    @Override
    public void close() {
        release.run();
    }
}
