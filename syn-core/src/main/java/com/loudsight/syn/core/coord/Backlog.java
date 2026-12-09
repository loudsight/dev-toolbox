package com.loudsight.syn.core.coord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The coordinator backlog, {@code coordinator-backlog.md} beside the plan: the Open items and rows that are neither in
 * flight nor handed over. It has the plan's grammar (an {@code ## Open items} checklist and one table with the plan's
 * header), so {@link CoordPlan} reads it and an entry row keeps naming its file under {@code entries/}. A missing
 * file is an empty backlog.
 */
public final class Backlog {

    /** The file name, in the plan's directory. */
    public static final String FILE = "coordinator-backlog.md";

    /** What a new backlog file starts as. */
    static final String SKELETON = """
            # Coordinator backlog

            Work that is neither in flight nor handed over. Read it only when the plan's ranked entries are not enough;
            `coord-next` lists what is due. Written by `coord-add-item` and `coord-backlog-move`.

            ## Open items
            """;

    private Backlog() {
    }

    /** Where the backlog of {@code plan} lies. */
    public static Path beside(Path plan) {
        return Objects.requireNonNull(plan.toAbsolutePath().normalize().getParent(), "absolute path").resolve(FILE);
    }

    /** The backlog of {@code plan} as an editor reads it; a missing one reads as the new file's text. */
    public static PlanFile file(Path plan) {
        return PlanFile.readOrNew(beside(plan), SKELETON);
    }

    /** The backlog in {@code plansDir}, parsed for reading only; empty when there is none. */
    static CoordPlan in(Path plansDir) {
        return CoordPlan.parse(read(plansDir.resolve(FILE)));
    }

    /** The text of the backlog of {@code plan}, for reading only; empty when there is none. */
    public static String textBeside(Path plan) {
        return read(beside(plan));
    }

    private static String read(Path file) {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The ids of the rows in {@code plan}'s table (backticks ignored); empty when it has no table. */
    static Set<String> rowIds(CoordPlan plan) {
        return plan.table().map(table -> table.rows().stream().map(row -> id(table, row))
                .collect(Collectors.toUnmodifiableSet())).orElse(Set.of());
    }

    static String id(CoordPlan.Table table, CoordPlan.Row row) {
        return row.cell(table, "id").orElse("").replace("`", "").strip();
    }
}
