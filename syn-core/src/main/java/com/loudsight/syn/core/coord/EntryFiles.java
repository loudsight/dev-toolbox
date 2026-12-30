package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The entry files of a pointer table ({@code entries/<ID>.md} next to the plan): where a row's {@code entry} cell
 * points, the text a new entry gets, and the lint rules {@code entry-missing}, {@code entry-orphan} and
 * {@code entry-section-missing}; a ready entry's Next action also feeds the {@code coord.reason-field} check ({@code <field>-reason-missing}). A legacy table
 * (no {@code entry} column) has none of this.
 */
public final class EntryFiles {

    /** The directory, next to the plan, that holds the entry files. */
    public static final String DIR = "entries";
    /** The sections a {@code ready} entry must carry, in order. */
    static final List<String> REQUIRED_SECTIONS = List.of("Goal", "Verify", "Next action");
    private static final Pattern HEADING = Pattern.compile("^##[ \\t]+(.+?)[ \\t]*$", Pattern.MULTILINE);
    /** The body under {@code ## Next action} (any case), up to the next {@code ##} heading or the end. */
    private static final Pattern NEXT_ACTION = Pattern.compile(
            "^##[ \\t]+next action[ \\t]*$(.*?)(?=^##[ \\t]|\\z)",
            Pattern.MULTILINE | Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private EntryFiles() {
    }

    /** The entry cell written for {@code id}. */
    public static String cell(String id) {
        return DIR + "/" + id + ".md";
    }

    /** The file {@code cell} names, resolved against {@code plansDir}; null for an empty cell or one that escapes it. */
    public static @Nullable Path resolve(Path plansDir, String cell) {
        String text = cell.replace("`", "").strip();
        if (text.isEmpty() || "-".equals(text)) {
            return null;
        }
        Path base = plansDir.toAbsolutePath().normalize();
        Path file = base.resolve(text).normalize();
        return file.startsWith(base) ? file : null;
    }

    /** The body of a new entry file: Goal, Verify, Next action, Why (a missing value is written {@code -}). */
    public static String render(String id, String goal, String verify, @Nullable String nextAction,
            @Nullable String why) {
        return "# " + id + "\n\n## Goal\n\n" + value(goal) + "\n\n## Verify\n\n" + value(verify)
                + "\n\n## Next action\n\n" + value(nextAction) + "\n\n## Why\n\n" + value(why) + "\n";
    }

    private static String value(@Nullable String text) {
        String stripped = text == null ? "" : text.strip();
        return stripped.isEmpty() ? "-" : stripped;
    }

    /** Adds the entry findings of {@code table}; one without an {@code entry} column adds none (the lint names it). */
    static void lint(CoordPlan.Table table, Path plansDir, CoordSettings settings, List<CoordPlanLint.Finding> findings) {
        if (table.column("entry") < 0) {
            return;
        }
        Set<Path> referenced = new HashSet<>();
        for (CoordPlan.Row row : table.rows()) {
            String id = row.cell(table, "id").orElse("?");
            String status = row.cell(table, "status").map(CoordPlanLint::statusWord).orElse("");
            Path file = resolve(plansDir, row.cell(table, "entry").orElse(""));
            if (file != null) {
                referenced.add(file);
            }
            if (RowStatus.finished(status)) {
                continue;
            }
            String text = file == null ? null : read(file);
            if (text == null) {
                findings.add(new CoordPlanLint.Finding(row.line(), "entry-missing", id + " "
                        + row.cell(table, "entry").orElse("").strip()));
            } else if (RowStatus.READY.is(status)) {
                sections(row.line(), id, text, findings);
                ReasonField.lint(settings, row.line(), id, nextAction(text), findings);
            }
        }
        referenced.addAll(backlogFiles(plansDir));
        orphans(plansDir, referenced, findings);
    }

    /** The entry files the {@link Backlog}'s rows name: moved there, not orphaned. */
    private static Set<Path> backlogFiles(Path plansDir) {
        Set<Path> files = new HashSet<>();
        Backlog.in(plansDir).table().ifPresent(table -> table.rows().forEach(row -> {
            Path file = resolve(plansDir, row.cell(table, "entry").orElse(""));
            if (file != null) {
                files.add(file);
            }
        }));
        return files;
    }

    private static void sections(int line, String id, String text, List<CoordPlanLint.Finding> findings) {
        Set<String> present = new HashSet<>();
        Matcher heading = HEADING.matcher(text);
        while (heading.find()) {
            present.add(heading.group(1).toLowerCase(Locale.ROOT));
        }
        for (String section : REQUIRED_SECTIONS) {
            if (!present.contains(section.toLowerCase(Locale.ROOT))) {
                findings.add(new CoordPlanLint.Finding(line, "entry-section-missing", id + " lacks '## " + section + "'"));
            }
        }
    }

    /** The body of the first {@code ## Next action} section; empty when the entry has none. */
    private static String nextAction(String text) {
        Matcher section = NEXT_ACTION.matcher(text);
        return section.find() ? section.group(1) : "";
    }

    private static void orphans(Path plansDir, Set<Path> referenced, List<CoordPlanLint.Finding> findings) {
        Path dir = plansDir.toAbsolutePath().normalize().resolve(DIR);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile).filter(file -> file.toString().endsWith(".md"))
                    .map(file -> file.toAbsolutePath().normalize()).filter(file -> !referenced.contains(file)).sorted()
                    .forEach(file -> findings.add(new CoordPlanLint.Finding(0, "entry-orphan", DIR + "/"
                            + dir.relativize(file) + " is named by no row")));
        } catch (IOException e) {
            findings.add(new CoordPlanLint.Finding(0, "entry-orphan", "cannot list " + dir + ": " + e.getMessage()));
        }
    }

    private static @Nullable String read(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
