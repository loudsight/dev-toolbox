package com.loudsight.syn.core.coord;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The backlog items {@code coord-next} surfaces. A line is due when any one of these holds: a {@code [due:]} date has
 * come; every {@code [after:]} entry, or every entry a row's {@code blocked-by} names, has landed; one of those entries
 * is in neither table nor the ledger (dropped, so it will never land); a fixed-date row has reached its latest start;
 * or a gate marker does not parse. A line with no gate is never due. Pure.
 */
public final class BacklogDue {

    private static final String LANDED = "landed";
    private static final String DROPPED = "dropped";

    /** One due line: the row id (empty for an Open item), its backlog line, why it is due and its text. */
    public record Item(String id, int line, String reason, String text) {
    }

    /** The due lines in file order, and what the backlog holds in all. */
    public record Report(List<Item> due, int openItems, int rows) {

        public Report {
            due = List.copyOf(due);
        }

        @Override
        public List<Item> due() {
            return List.copyOf(due);
        }
    }

    /** What the gates are judged against. */
    private record World(Map<String, String> statuses, Set<String> ledgerLanded, LocalDate today, OptionalInt buffer) {
    }

    private BacklogDue() {
    }

    /** The due lines of {@code backlog} on {@code today}; {@code bufferDays} is the fixed-date buffer setting. */
    public static Report of(CoordPlan backlog, CoordPlan plan, Set<String> ledgerLanded, LocalDate today,
            OptionalInt bufferDays) {
        Map<String, String> statuses = new HashMap<>();
        statuses(backlog, statuses);
        statuses(plan, statuses);
        World world = new World(statuses, ledgerLanded, today, bufferDays);
        List<Item> due = new ArrayList<>();
        for (CoordPlan.OpenItem item : backlog.openItems()) {
            add(due, "", item.line(), item.text(), marked(item.text(), world));
        }
        backlog.table().ifPresent(table -> table.rows()
                .forEach(row -> row(backlog, table, row, world, due)));
        return new Report(due, backlog.openItems().size(),
                backlog.table().map(table -> table.rows().size()).orElse(0));
    }

    private static void statuses(CoordPlan plan, Map<String, String> into) {
        plan.table().ifPresent(table -> table.rows().forEach(row -> into.put(Backlog.id(table, row),
                EntryRow.of(table, row).status())));
    }

    private static void row(CoordPlan backlog, CoordPlan.Table table, CoordPlan.Row row, World world, List<Item> due) {
        EntryRow entry = EntryRow.of(table, row);
        List<String> reasons = marked(backlog.lines().get(row.line() - 1), world);
        List<String> blockers = EntryView.blockedBy(entry.blockedBy(), table).rows().stream()
                .map(EntryView.Dependency::id).toList();
        gate(blockers, world, reasons);
        fixedDate(entry.entryClass(), world, reasons);
        String title = row.cell(table, "title").or(() -> row.cell(table, "goal")).orElse("");
        String file = row.cell(table, "entry").map(cell -> " (" + cell + ")").orElse("");
        add(due, Backlog.id(table, row), row.line(), title + file, reasons);
    }

    private static void add(List<Item> due, String id, int line, String text, List<String> reasons) {
        if (!reasons.isEmpty()) {
            due.add(new Item(id, line, String.join("; ", reasons), text));
        }
    }

    /** Why the line's gate markers make it due; empty when they do not. */
    private static List<String> marked(String line, World world) {
        BacklogGate gate = BacklogGate.parse(line);
        List<String> reasons = new ArrayList<>();
        gate.due().stream().filter(day -> !day.isAfter(world.today())).findFirst()
                .ifPresent(day -> reasons.add("due " + day));
        gate(gate.after(), world, reasons);
        gate.unreadable().forEach(marker -> reasons.add("unreadable gate " + marker));
        return reasons;
    }

    /** Adds a reason when every id in {@code ids} has landed, or one of them is gone. */
    private static void gate(List<String> ids, World world, List<String> reasons) {
        if (ids.isEmpty()) {
            return;
        }
        List<String> gone = ids.stream().filter(id -> {
            String status = world.statuses().get(id);
            return status == null ? !world.ledgerLanded().contains(id) : DROPPED.equals(status);
        }).toList();
        if (!gone.isEmpty()) {
            reasons.add(String.join(", ", gone) + " is in no table or the ledger (dropped?)");
        } else if (ids.stream().allMatch(id -> {
            String status = world.statuses().get(id);
            return status == null || LANDED.equals(status);
        })) {
            reasons.add(String.join(", ", ids) + " landed");
        }
    }

    private static void fixedDate(String cell, World world, List<String> reasons) {
        EntryClass entryClass = EntryClass.parse(cell).orElse(null);
        if (entryClass == null || entryClass.kind() != EntryClass.Kind.FIXED_DATE) {
            return;
        }
        LocalDate latest = entryClass.latestStart(world.buffer().orElse(0)).orElseThrow();
        if (!world.today().isBefore(latest)) {
            reasons.add("fixed-date, start by " + latest + " (due " + entryClass.due() + ")"
                    + (world.buffer().isPresent() ? "" : ", " + CoordSettings.FIXED_DATE_BUFFER_DAYS + " unset"));
        }
    }
}
