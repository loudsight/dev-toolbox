package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The done archive {@code coord-close-item} writes, {@code archive/coordinator-done.md} beside the plan: the items
 * closed in one coordinator session, which its first line names. The first close of another session replaces the file;
 * later closes of the same session add to it. A file whose first line names no session is never replaced.
 */
public final class DoneArchive {

    private static final String HEADING = "# Coordinator done, session ";
    private static final Pattern SESSION = Pattern.compile("[A-Za-z0-9_-]{1,80}");

    /** What a close does to the file. */
    public enum Change {
        START, REPLACE, APPEND
    }

    private final Path file;
    private final String session;
    private final Change change;
    private final String held;

    private DoneArchive(Path file, String session, Change change, String held) {
        this.file = file;
        this.session = session;
        this.change = change;
        this.held = held;
    }

    /**
     * The identity of the closing session: {@code given} ({@code --session}) when there is one, else
     * {@code environment}. Refused when there is neither, or it is not one plain word.
     */
    public static String session(@Nullable String given, @Nullable String environment) {
        String id = given != null ? given : environment;
        if (id == null || id.isBlank()) {
            throw new CoordRowClose.Refusal("no session identity (CLAUDE_CODE_SESSION_ID is unset or --session is "
                    + "blank), so the done archive cannot tell whether to add or replace; pass --session ID, the same "
                    + "for every close of one coordinator session");
        }
        if (!SESSION.matcher(id).matches()) {
            throw new CoordRowClose.Refusal("a session identity is 1 to 80 letters, digits, '-' or '_'");
        }
        return id;
    }

    /** Where the archive of {@code plan} (an absolute path) lies. */
    public static Path beside(Path plan) {
        return Objects.requireNonNull(plan.getParent(), "absolute path").resolve("archive/coordinator-done.md");
    }

    /** Looks at {@code file} as it is now, to decide what a close by {@code session} does to it. */
    public static DoneArchive open(Path file, String session) {
        if (!Files.exists(file)) {
            return new DoneArchive(file, session, Change.START, "");
        }
        String content = new String(bytes(file), StandardCharsets.UTF_8);
        if (content.isEmpty()) {
            return new DoneArchive(file, session, Change.START, "");
        }
        String first = content.lines().findFirst().orElse("");
        String held = first.startsWith(HEADING) ? first.substring(HEADING.length()) : "";
        if (!SESSION.matcher(held).matches()) {
            throw new CoordRowClose.Refusal(file + " does not start with '" + HEADING + "ID', so it is not replaced; "
                    + "move or remove it in kb first");
        }
        return new DoneArchive(file, session, held.equals(session) ? Change.APPEND : Change.REPLACE, held);
    }

    public Path path() {
        return file;
    }

    public Change change() {
        return change;
    }

    /** The session the file named when opened; empty when it was missing or empty. */
    public String held() {
        return held;
    }

    /** Adds {@code line} under this session's heading, first dropping what another session left. */
    public void write(String line) {
        try {
            Files.createDirectories(Objects.requireNonNull(file.getParent(), "absolute path"));
            if (change == Change.APPEND) {
                byte[] bytes = bytes(file);
                String lead = bytes[bytes.length - 1] == '\n' ? "" : "\n";
                Files.writeString(file, lead + line + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            } else {
                Files.writeString(file, HEADING + session + "\n\n" + line + "\n", StandardCharsets.UTF_8);
            }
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
