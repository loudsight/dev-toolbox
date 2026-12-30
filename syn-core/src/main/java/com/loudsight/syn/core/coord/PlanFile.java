package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The coordinator plan file as its editors ({@code coord-close-row}, {@code coord-add-entry}) read and write it: read
 * only when it round trips byte for byte through {@link CoordPlan}, located in the kb clone that holds it, checked
 * for uncommitted changes there, written back (plainly, or compare-and-swap against the bytes first read) and
 * committed alone in kb. Git goes through {@link GitRunner}; it never pushes.
 */
public final class PlanFile {

    /** The kb clone holding the plan, and the plan's path in it. */
    public record Kb(Path dir, String plan) {
    }

    private final Path file;
    private final byte[] bytes;
    private final String content;
    private final boolean exists;

    private PlanFile(Path file, byte[] bytes, String content, boolean exists) {
        this.file = file;
        this.bytes = bytes.clone();
        this.content = content;
        this.exists = exists;
    }

    /** As {@link #read}; a file not there yet reads as {@code initial} and is created by the first write. */
    static PlanFile readOrNew(Path file, String initial) {
        return Files.exists(file) ? read(file)
                : new PlanFile(file, initial.getBytes(StandardCharsets.UTF_8), initial, false);
    }

    /** Reads {@code file}, refused when it is missing or decoding and re-encoding it would not give the same bytes. */
    public static PlanFile read(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new CoordRowClose.Refusal("no plan file at " + file);
        }
        byte[] bytes = bytes(file);
        String content = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(CoordPlan.parse(content).render().getBytes(StandardCharsets.UTF_8), bytes)) {
            throw new CoordRowClose.Refusal(file + " does not round trip byte for byte (not UTF-8?); nothing written");
        }
        return new PlanFile(file, bytes, content, true);
    }

    /** The same file as read, for a holder that hands it out. */
    PlanFile copy() {
        return new PlanFile(file, bytes, content, exists);
    }

    /** Whether the file was there when read. */
    boolean exists() {
        return exists;
    }

    public Path path() {
        return file;
    }

    /** The text as read. */
    public String content() {
        return content;
    }

    /** The kb clone holding the plan; null when the plan is in no git repo. */
    public @Nullable Kb kb(GitRunner git) {
        Path dir = Objects.requireNonNull(file.toAbsolutePath().getParent(), "absolute path");
        var top = git.run(dir, "rev-parse", "--show-toplevel");
        if (!top.ok()) {
            return null;
        }
        try {
            Path relative = Path.of(top.stdout().strip()).toRealPath().relativize(file.toRealPath());
            Path root = Objects.requireNonNull(file.getRoot(), "absolute path");
            Path kbDir = root.resolve(file.subpath(0, file.getNameCount() - relative.getNameCount()));
            return new Kb(kbDir, relative.toString().replace('\\', '/'));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whether the plan has uncommitted changes in {@code kb}. */
    public static boolean dirty(Kb kb, GitRunner git) {
        return dirty(kb, kb.plan(), git);
    }

    /** Whether {@code path} (kb-relative) has uncommitted changes in {@code kb}. */
    public static boolean dirty(Kb kb, String path, GitRunner git) {
        return !git.run(kb.dir(), "status", "--porcelain", "--", path).stdout().isBlank();
    }

    /** {@code file} relative to {@code kb}'s clone, or null when it lies outside it. */
    public static @Nullable String inKb(Kb kb, Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        return absolute.startsWith(kb.dir()) ? kb.dir().relativize(absolute).toString().replace('\\', '/') : null;
    }

    /** Writes {@code text} over the plan without looking at what is there now. */
    public void overwrite(String text) {
        try {
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Compare-and-swap: re-reads the plan and writes {@code text} only when it still holds the bytes first read. */
    public void writeIfUnchanged(String text) {
        boolean unchanged = exists ? Files.isRegularFile(file) && Arrays.equals(bytes(file), bytes) : Files.notExists(file);
        if (!unchanged) {
            throw new CoordRowClose.Refusal(file + " changed since it was read; nothing written, run again");
        }
        overwrite(text);
    }

    /**
     * Moves text between two files: writes {@code first} (the one gaining text, so an interruption duplicates rather
     * than loses it), then this one, each compare-and-swap; when this one cannot be written, {@code first} is put back.
     */
    public void writeAfter(PlanFile first, String firstText, String text) {
        first.writeIfUnchanged(firstText);
        try {
            writeIfUnchanged(text);
        } catch (RuntimeException e) {
            first.restore();
            throw e;
        }
    }

    /** Puts the file back as it was first read. */
    private void restore() {
        if (exists) {
            overwrite(content);
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Commits the plan path alone ({@code git commit -- <path>} leaves anything else staged out); never pushes. */
    public static String commit(Kb kb, String message, GitRunner git) {
        return commit(kb, List.of(kb.plan()), message, git);
    }

    /** Commits {@code paths} (kb-relative, the plan among them) and nothing else in one commit; never pushes. */
    public static String commit(Kb kb, List<String> paths, String message, GitRunner git) {
        List<String> add = new ArrayList<>(List.of("add", "--"));
        add.addAll(paths);
        git.run(kb.dir(), null, add);
        List<String> commit = new ArrayList<>(List.of("commit", "-q", "-m", message, "--"));
        commit.addAll(paths);
        var committed = git.run(kb.dir(), null, commit);
        if (!committed.ok()) {
            throw new CoordRowClose.Refusal("the kb commit failed; the plan is written but not committed in " + kb.dir());
        }
        String hash = git.run(kb.dir(), "rev-parse", "--short", "HEAD").stdout().strip();
        return "committed " + hash + "; push it with: git -C " + kb.dir() + " push";
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
