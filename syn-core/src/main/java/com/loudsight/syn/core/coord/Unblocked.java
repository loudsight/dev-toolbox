package com.loudsight.syn.core.coord;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The entries a landed close unblocks: ready or blocked rows whose {@code blocked-by} names the closed entry and whose
 * every blocking row is now landed (an {@code owner:} action or {@code until:} trigger is the owner's to clear, so
 * it does not hold the row here). Pure; reads the plan as it will be after the close.
 */
public final class Unblocked {

    private static final Set<String> WAITING = Set.of("ready", "blocked");
    private static final String LANDED = "landed";

    private Unblocked() {
    }

    /** The ids, in table order, of the rows that landing {@code id} unblocks in {@code content}. */
    public static List<String> after(String content, String id) {
        return after(content, id, Set.of());
    }

    /** As above; a dependency absent from the plan but in {@code ledgerLanded} counts as landed. */
    public static List<String> after(String content, String id, Set<String> ledgerLanded) {
        CoordPlan.Table table = CoordPlan.parse(content).table().orElse(null);
        if (table == null) {
            return List.of();
        }
        List<String> unblocked = new ArrayList<>();
        for (CoordPlan.Row row : table.rows()) {
            EntryRow entry = EntryRow.of(table, row);
            if (WAITING.contains(entry.status()) && unblockedBy(EntryView.blockedBy(entry.blockedBy(), table, ledgerLanded), id)) {
                unblocked.add(entry.id());
            }
        }
        return List.copyOf(unblocked);
    }

    private static boolean unblockedBy(EntryView.BlockedBy blockedBy, String id) {
        List<EntryView.Dependency> rows = blockedBy.rows();
        return rows.stream().anyMatch(row -> row.id().equals(id))
                && rows.stream().allMatch(row -> LANDED.equals(row.status()));
    }
}
