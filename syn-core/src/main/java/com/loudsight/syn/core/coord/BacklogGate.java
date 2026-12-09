package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The gate markers a backlog line may carry: {@code [due:YYYY-MM-DD]} (due from that day) and {@code [after:T-A,T-B]}
 * (due once those entries have landed). Text inside backticks is never a marker. A marker that does not parse is kept
 * in {@code unreadable}, so the line is surfaced rather than hidden.
 */
record BacklogGate(List<LocalDate> due, List<String> after, List<String> unreadable) {

    private static final Pattern CODE_OR_MARKER = Pattern.compile("(`[^`]*`)|\\s*\\[(due|after):([^\\]]*)\\]");
    private static final Pattern ID_SEPARATOR = Pattern.compile("[,\\s]+");
    private static final String DUE = "due";

    BacklogGate {
        due = List.copyOf(due);
        after = List.copyOf(after);
        unreadable = List.copyOf(unreadable);
    }

    @Override
    public List<LocalDate> due() {
        return List.copyOf(due);
    }

    @Override
    public List<String> after() {
        return List.copyOf(after);
    }

    @Override
    public List<String> unreadable() {
        return List.copyOf(unreadable);
    }

    static BacklogGate parse(String line) {
        List<LocalDate> due = new ArrayList<>();
        List<String> after = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        Matcher found = CODE_OR_MARKER.matcher(line);
        while (found.find()) {
            if (found.group(1) != null) {
                continue;
            }
            String value = found.group(3).strip();
            LocalDate day = DUE.equals(found.group(2)) ? date(value) : null;
            List<String> ids = Arrays.stream(ID_SEPARATOR.split(value)).filter(id -> !id.isEmpty()).toList();
            if (day != null) {
                due.add(day);
            } else if (!DUE.equals(found.group(2)) && !ids.isEmpty()) {
                after.addAll(ids);
            } else {
                unreadable.add(found.group().strip());
            }
        }
        return new BacklogGate(due, after, unreadable);
    }

    /**
     * {@code line} with the markers for {@code day} and {@code ids} appended, each replacing the markers of its own
     * kind; unchanged when neither is given.
     */
    static String set(String line, @Nullable LocalDate day, List<String> ids) {
        String text = line;
        if (day != null) {
            text = without(text, DUE) + " [due:" + day + "]";
        }
        if (!ids.isEmpty()) {
            text = without(text, "after") + " [after:" + String.join(",", ids) + "]";
        }
        return text;
    }

    private static String without(String line, String kind) {
        return CODE_OR_MARKER.matcher(line).replaceAll(found -> Matcher.quoteReplacement(
                kind.equals(found.group(2)) ? "" : found.group()));
    }

    /**
     * Refuses a gate that could not work: a date already past, or an {@code after} id that is no row of the plan or the
     * backlog and no landed entry.
     */
    static void refuseBad(@Nullable LocalDate day, List<String> ids, LocalDate today, Set<String> known) {
        if (day != null && day.isBefore(today)) {
            throw new CoordRowClose.Refusal("--due " + day + " is before today (" + today + ")");
        }
        List<String> unknown = ids.stream().filter(id -> !known.contains(id)).toList();
        if (!unknown.isEmpty()) {
            throw new CoordRowClose.Refusal("--after names no row of the plan or backlog and no landed entry: "
                    + String.join(", ", unknown));
        }
    }

    private static @Nullable LocalDate date(String value) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
