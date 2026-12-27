package com.loudsight.syn.core.coord;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One thing work waits for, in the forms a {@code blocked-by} cell and a {@code [waiting: ...]} mark share, parts
 * separated by {@code ;}: {@code after YYYY-MM-DD HH:MM ET}, {@code until: ...}, {@code owner: ...} and row ids. A time
 * gate needs its date, so that it does not close again the next day.
 */
public sealed interface Gate {

    /** The zone of every time gate. */
    ZoneId EASTERN = ZoneId.of("America/New_York");
    /** A dated time gate, wherever it stands. */
    Pattern DATED = Pattern.compile("\\bafter\\s+(\\d{4}-\\d{2}-\\d{2})\\s+([01]?\\d|2[0-3]):([0-5]\\d)\\s+ET\\b",
            Pattern.CASE_INSENSITIVE);
    /** A time of day without its date, wherever it stands. */
    Pattern CLOCK = Pattern.compile("\\bafter\\s+([01]?\\d|2[0-3]):([0-5]\\d)\\s+ET\\b", Pattern.CASE_INSENSITIVE);

    /** Whether it still holds the work back at {@code now}. */
    boolean unmet(Instant now, Predicate<String> landed);

    /** Why it may not be written, given the row ids there are; empty when it may. */
    Optional<String> defect(Set<String> ids);

    /** From a moment on. */
    record Moment(Instant at) implements Gate {
        @Override
        public boolean unmet(Instant now, Predicate<String> landed) {
            return now.isBefore(at);
        }

        @Override
        public Optional<String> defect(Set<String> ids) {
            return Optional.empty();
        }
    }

    /** A time of day without its date: read on each day, and refused where it can be written with one. */
    record Daily(String text, LocalTime at) implements Gate {
        @Override
        public boolean unmet(Instant now, Predicate<String> landed) {
            return LocalTime.ofInstant(now, EASTERN).isBefore(at);
        }

        @Override
        public Optional<String> defect(Set<String> ids) {
            return Optional.of("'" + text + "' needs its date: after YYYY-MM-DD HH:MM ET");
        }
    }

    /** {@code until:} something this command cannot read, so it holds until the text is removed. */
    record Until(String what) implements Gate {
        @Override
        public boolean unmet(Instant now, Predicate<String> landed) {
            return true;
        }

        @Override
        public Optional<String> defect(Set<String> ids) {
            return Optional.empty();
        }
    }

    /** {@code owner:} a question pending the owner. */
    record Owner(String question) implements Gate {
        @Override
        public boolean unmet(Instant now, Predicate<String> landed) {
            return true;
        }

        @Override
        public Optional<String> defect(Set<String> ids) {
            return Optional.empty();
        }
    }

    /** Rows that have to land. */
    record Rows(String text, List<String> rows) implements Gate {
        public Rows {
            rows = List.copyOf(rows);
        }

        @Override
        public boolean unmet(Instant now, Predicate<String> landed) {
            return !rows.stream().allMatch(landed);
        }

        @Override
        public Optional<String> defect(Set<String> ids) {
            return ids.containsAll(rows) ? Optional.empty()
                    : Optional.of("'" + text + "' is not after YYYY-MM-DD HH:MM ET, until:, owner: or a row id");
        }
    }

    /** The parts of a gate text as written, backticks and blank or {@code -} parts left out. */
    static List<String> parts(String text) {
        return Arrays.stream(text.replace("`", "").split(";", -1)).map(String::strip)
                .filter(part -> !part.isEmpty() && !"-".equals(part)).toList();
    }

    /** The gate one part is. */
    static Gate parse(String part) {
        Matcher dated = DATED.matcher(part);
        if (dated.matches()) {
            Optional<Instant> at = moment(dated);
            if (at.isPresent()) {
                return new Moment(at.get());
            }
        }
        Matcher clock = CLOCK.matcher(part);
        if (clock.matches()) {
            return new Daily(part, LocalTime.of(Integer.parseInt(clock.group(1)), Integer.parseInt(clock.group(2))));
        }
        if (part.regionMatches(true, 0, "owner:", 0, "owner:".length())) {
            return new Owner(part.substring("owner:".length()).strip());
        }
        if (part.regionMatches(true, 0, "until:", 0, "until:".length())) {
            return new Until(part.substring("until:".length()).strip());
        }
        return new Rows(part, Arrays.stream(part.split("[,\\s]+")).toList());
    }

    /** The moment of a {@link #DATED} match; empty when it is no date. */
    static Optional<Instant> moment(Matcher dated) {
        try {
            return Optional.of(ZonedDateTime.of(LocalDate.parse(dated.group(1)),
                    LocalTime.of(Integer.parseInt(dated.group(2)), Integer.parseInt(dated.group(3))), EASTERN)
                    .toInstant());
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

    /**
     * {@code plan} with the time gates reached at {@code now} taken out of its {@code blocked-by} cells, so that the
     * dispatch order sees those rows as free; a gate still ahead stays and keeps its row waiting.
     */
    static CoordPlan release(CoordPlan plan, Instant now) {
        CoordPlan.Table table = plan.table().orElse(null);
        int column = table == null ? -1 : table.column("blocked-by");
        if (table == null || column < 0) {
            return plan;
        }
        List<String> lines = new ArrayList<>(plan.lines());
        boolean changed = false;
        for (CoordPlan.Row row : table.rows()) {
            if (column >= row.cells().size()) {
                continue;
            }
            List<String> parts = parts(row.cells().get(column));
            List<String> open = parts.stream()
                    .filter(part -> !(parse(part) instanceof Moment moment && !moment.unmet(now, id -> false)))
                    .toList();
            if (open.size() < parts.size()) {
                List<String> cells = new ArrayList<>(row.cells());
                cells.set(column, open.isEmpty() ? "-" : String.join("; ", open));
                lines.set(row.line() - 1, "| " + String.join(" | ", cells) + " |");
                changed = true;
            }
        }
        return changed ? CoordPlan.parse(String.join("\n", lines)) : plan;
    }
}
