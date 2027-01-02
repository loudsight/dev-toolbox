package com.loudsight.scriptkit;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * An external command: the replacement for backticks, pipes and GNU {@code timeout} (absent on
 * macOS) in shell scripts. Arguments are passed as a list, never re-split by a shell.
 */
@SuppressFBWarnings(
        value = "COMMAND_INJECTION",
        justification = "Running commands is this class's purpose; its callers are the repo's own scripts, run by a developer or agent, not a service handling outside input.")
public final class Cmd {

    /** What the output is given after the command exits, even when the limit has all but passed. */
    private static final Duration DRAIN_GRACE = Duration.ofSeconds(1);

    /** Its own thread per pipe: one left blocked by an orphan must not starve a shared pool or keep the JVM alive. */
    private static final Executor PIPES = task -> Thread.ofPlatform().daemon().name("cmd-pipe").start(task);

    private final List<String> command;
    private final Map<String, String> environment = new LinkedHashMap<>();
    private @Nullable Path directory;
    private @Nullable Duration timeout;
    private @Nullable String timeoutAdvice;
    private @Nullable String input;
    private boolean mergeErr;
    private ProcessBuilder.Redirect errors = ProcessBuilder.Redirect.INHERIT;

    private Cmd(List<String> command) {
        this.command = List.copyOf(command);
    }

    public static Cmd of(String... command) {
        return new Cmd(List.of(command));
    }

    public static Cmd of(List<String> command) {
        return new Cmd(command);
    }

    public Cmd dir(Path dir) {
        this.directory = dir;
        return this;
    }

    public Cmd env(String name, String value) {
        environment.put(name, value);
        return this;
    }

    /**
     * Fails the call once this elapses, killing the command and the processes it started. A command that has exited
     * while a process it left behind still holds its captured output fails the same way; that orphan cannot be
     * found any more, so it is left running.
     */
    public Cmd timeout(Duration limit) {
        this.timeout = limit;
        return this;
    }

    /** As {@link #timeout(Duration)}, adding {@code advice} to the failure's message. */
    public Cmd timeout(Duration limit, String advice) {
        this.timeoutAdvice = advice;
        return timeout(limit);
    }

    /** Throws stderr away ({@code 2>/dev/null}). */
    public Cmd discardErr() {
        this.errors = ProcessBuilder.Redirect.DISCARD;
        return this;
    }

    /** Sends stderr wherever stdout goes ({@code 2>&1}). */
    public Cmd mergeErr() {
        this.mergeErr = true;
        return this;
    }

    public Cmd stdin(String text) {
        this.input = text;
        return this;
    }

    public List<String> command() {
        return command;
    }

    /** The command as a shell would print it, for logs and dry runs. */
    @Override
    public String toString() {
        return command.stream().map(Shell::quote).collect(Collectors.joining(" "));
    }

    /** Runs with stdout captured and stderr passed through to this process's stderr (or captured too, under {@link #mergeErr}). */
    public Result capture() {
        return run(builder().redirectError(errors), true);
    }

    /** Runs with stdout and stderr passed through; returns the exit code. */
    public int stream() {
        ProcessBuilder builder = builder()
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(errors);
        return run(builder, false).exitCode();
    }

    /** Runs with stdout written to {@code file} ({@code > file}), stderr passed through; returns the exit code. */
    public int toFile(Path file) {
        ProcessBuilder builder = builder()
                .redirectOutput(file.toFile())
                .redirectError(errors);
        return run(builder, false).exitCode();
    }

    private ProcessBuilder builder() {
        ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(command));
        if (directory != null) {
            builder.directory(directory.toFile());
        }
        builder.environment().putAll(environment);
        builder.redirectErrorStream(mergeErr);
        if (input == null) {
            builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
        }
        return builder;
    }

    private Result run(ProcessBuilder builder, boolean captureOutput) {
        try {
            Process process = builder.start();
            long deadline = timeout == null ? 0 : System.nanoTime() + timeout.toNanos();
            // Both pipes have their own thread: a full one would otherwise block this one, past any limit.
            CompletableFuture<String> stdout = captureOutput
                    ? CompletableFuture.supplyAsync(() -> readAll(process.getInputStream()), PIPES)
                    : CompletableFuture.completedFuture("");
            String text = input;
            CompletableFuture<Void> fed = text == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.runAsync(() -> write(process.getOutputStream(), text), PIPES);
            if (timeout == null) {
                process.waitFor();
            } else if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                kill(process);
                throw timedOut("");
            }
            await(fed, deadline);
            return new Result(process.exitValue(), await(stdout, deadline));
        } catch (IOException e) {
            throw new CmdException("could not start: " + this, e);
        } catch (ExecutionException e) {
            throw new CmdException("could not run: " + this, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CmdException("interrupted: " + this, e);
        }
    }

    private <T> T await(CompletableFuture<T> pipe, long deadline) throws InterruptedException, ExecutionException {
        if (timeout == null) {
            return pipe.get();
        }
        try {
            return pipe.get(Math.max(deadline - System.nanoTime(), DRAIN_GRACE.toNanos()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ignored) {
            throw timedOut(" (it exited, but a process it started still holds its pipes)");
        }
    }

    /** The descendants are listed first: once their parent is dead they cannot be found. */
    private static void kill(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
    }

    private CmdException timedOut(String detail) {
        return new CmdException("timed out after " + timeout + ": " + this + detail + (timeoutAdvice == null ? "" : "; " + timeoutAdvice), true);
    }

    private static void write(OutputStream stream, String text) {
        try (stream) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String readAll(InputStream stream) {
        try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A finished command's exit code and captured stdout. */
    public record Result(int exitCode, String stdout) {

        public boolean ok() {
            return exitCode == 0;
        }

        public List<String> lines() {
            return stdout.isEmpty() ? List.of() : stdout.lines().toList();
        }

        /** The trimmed stdout, or an exception naming the exit code. */
        public String orThrow() {
            if (!ok()) {
                throw new CmdException("exited " + exitCode);
            }
            return stdout.strip();
        }
    }

    /** A command that could not run, timed out, or failed where success was required. */
    public static final class CmdException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final boolean timedOut;

        CmdException(String message) {
            this(message, false);
        }

        private CmdException(String message, boolean timedOut) {
            super(message);
            this.timedOut = timedOut;
        }

        CmdException(String message, Throwable cause) {
            super(message, cause);
            this.timedOut = false;
        }

        /** Whether the command's {@link Cmd#timeout} passed, rather than it failing some other way. */
        public boolean timedOut() {
            return timedOut;
        }
    }
}
