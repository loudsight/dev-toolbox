package com.loudsight.syn.core.coord;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Objects;
import java.util.OptionalInt;
import org.jspecify.annotations.Nullable;

/**
 * The backlog cap ({@code coord.backlog.cap}; unset: no cap). The backlog's count is every Open item and table row of
 * the plan and of the {@link Backlog} beside it, so moving a line between them changes nothing. Adds are free until the
 * count has been seen below the cap; from then on an add that would leave more than the cap is refused. That it was
 * seen is kept in {@value #LATCH_FILE} beside the plan, to be committed with it: the file's presence is the state.
 */
public final class BacklogCap {

    /** The latch, in the plan's directory. */
    public static final String LATCH_FILE = "backlog-cap.tsv";

    private static final String HEADER = "date\tcount";

    private BacklogCap() {
    }

    /** The entries of one file: its checkbox Open items and its table rows. */
    public static int count(CoordPlan file) {
        long items = file.openItems().stream().filter(CoordPlan.OpenItem::checkbox).count();
        return (int) items + file.table().map(table -> table.rows().size()).orElse(0);
    }

    /** Whether the count has been recorded below the cap. */
    public static boolean latched(Path plansDir) {
        return latch(plansDir).exists();
    }

    /** Records that the count was seen below the cap; an earlier record is kept. */
    public static PlanFile record(Path plansDir, int count, LocalDate day) {
        PlanFile latch = latch(plansDir);
        if (!latch.exists()) {
            latch.writeIfUnchanged(HEADER + "\n" + day + "\t" + count + "\n");
        }
        return latch;
    }

    /**
     * Judges an add of one entry to {@code plan} or its {@code backlog}, both as read before the add. Refused when the
     * cap is active and the add would leave more than it. Otherwise returns the latch to write once the add is written,
     * or null when there is nothing to record: no cap, not yet below it, or already recorded.
     */
    public static @Nullable Latch guard(OptionalInt cap, PlanFile plan, PlanFile backlog, LocalDate day) {
        if (cap.isEmpty()) {
            return null;
        }
        Path plansDir = Objects.requireNonNull(plan.path().toAbsolutePath().getParent(), "absolute path");
        int limit = cap.getAsInt();
        int count = count(CoordPlan.parse(plan.content())) + count(CoordPlan.parse(backlog.content()));
        boolean latched = latched(plansDir);
        if (!latched && count >= limit) {
            return null;
        }
        if (count + 1 > limit) {
            throw new CoordRowClose.Refusal("backlog cap: " + count + " entries, and this add would leave "
                    + (count + 1) + " (cap " + limit + ", active since the backlog first went below it); close or merge "
                    + "an item first");
        }
        return latched ? null : new Latch(plansDir, count, day);
    }

    /** A first observation below the cap, not yet written. */
    public record Latch(Path plansDir, int count, LocalDate day) {

        public Path path() {
            return plansDir.resolve(LATCH_FILE);
        }

        /** Writes the latch and returns it, for the commit. */
        public PlanFile write() {
            return record(plansDir, count, day);
        }
    }

    private static PlanFile latch(Path plansDir) {
        return PlanFile.readOrNew(plansDir.resolve(LATCH_FILE), "");
    }
}
