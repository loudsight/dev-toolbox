package com.loudsight.syn.core.coord;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;

/**
 * The coordinator's policy settings ({@code coord.*} in {@code .syn/config.properties}). Policy numbers have no
 * defaults (only {@code coord.expedite.cap}, 1, and the two document paths do): an unset number is reported by the
 * check that needs it as a {@code setting-missing} finding. Every value is validated when the settings are read,
 * so a malformed one fails the whole command with a {@link Malformed} naming the key.
 */
public final class CoordSettings {

    public static final String OBJECTIVES = "coord.objectives";
    public static final String ROADMAP = "coord.roadmap";
    public static final String OWNER_UTILITY_CAP = "coord.lane.owner-utility.cap";
    public static final String TOOLING_CAP = "coord.lane.tooling.cap";
    public static final String OPS_SHARE = "coord.lane.ops.share";
    public static final String EXPEDITE_CAP = "coord.expedite.cap";
    public static final String FIXED_DATE_BUFFER_DAYS = "coord.fixed-date.buffer-days";
    public static final String DISPATCH_MAX = "coord.dispatch.max";
    public static final String FLOOR_PERCENT = "coord.floor.percent";
    public static final String FLOOR_WINDOW_DAYS = "coord.floor.window-days";
    public static final String LEDGER = "coord.ledger";
    public static final String PLAN_MAX_BYTES = "coord.plan.max-bytes";
    public static final String PLAN = "coord.plan";
    public static final String BACKLOG_CAP = "coord.backlog.cap";
    public static final String DECISIONS = "coord.decisions";
    /** The branch work lands on: the worktree commands' own key, so one setting names it for both. */
    public static final String BRANCH = "worktree.branch";
    public static final String REASON_FIELD = "coord.reason-field";
    public static final String DECISION_ASK = "coord.decision.ask";

    /** The categories always asked when {@link #DECISION_ASK} is unset. */
    public static final List<String> DEFAULT_DECISION_ASK = List.of("deploy", "release", "data-delete", "credential",
            "money", "public-interface");

    /** The whole-number keys (each a count or days, 0 or more). */
    private static final List<String> COUNTS = List.of(
            OWNER_UTILITY_CAP, TOOLING_CAP, EXPEDITE_CAP, FIXED_DATE_BUFFER_DAYS, DISPATCH_MAX, FLOOR_WINDOW_DAYS,
            PLAN_MAX_BYTES, BACKLOG_CAP);

    /** A setting whose value does not parse; the command exits 2 with this message. */
    public static final class Malformed extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        Malformed(String key, String value, String expected) {
            super(key + "='" + value + "' is not " + expected);
        }
    }

    private final Function<String, Optional<String>> lookup;

    private CoordSettings(Function<String, Optional<String>> lookup) {
        this.lookup = lookup;
    }

    /** Settings read through {@code lookup} (blank values count as absent); throws {@link Malformed} on a bad value. */
    public static CoordSettings of(Function<String, Optional<String>> lookup) {
        CoordSettings settings = new CoordSettings(key -> lookup.apply(key).map(String::strip).filter(v -> !v.isEmpty()));
        settings.validate();
        return settings;
    }

    /** No settings at all: the documented defaults, every policy number unset. */
    public static CoordSettings defaults() {
        return of(ignoredKey -> Optional.empty());
    }

    private void validate() {
        COUNTS.forEach(this::count);
        opsShare();
        floorPercent();
        reasonField();
        decisionAsk();
    }

    /**
     * The decision categories that are always asked and never logged as a default ({@code coord.decision.ask}, a comma
     * list of lowercase words; default {@link #DEFAULT_DECISION_ASK}). A listed category that is also reversible is
     * asked.
     */
    public Set<String> decisionAsk() {
        Optional<String> value = lookup.apply(DECISION_ASK);
        if (value.isEmpty()) {
            return Set.copyOf(DEFAULT_DECISION_ASK);
        }
        Set<String> categories = new LinkedHashSet<>();
        for (String part : value.get().split("\\s*,\\s*", -1)) {
            if (!part.matches("[a-z][a-z0-9-]*")) {
                throw new Malformed(DECISION_ASK, value.get(), "a comma list of lowercase words (letters, digits, -)");
            }
            categories.add(part);
        }
        return Set.copyOf(categories);
    }

    /** The coordinator plan, repo-relative (default {@code kb/plans/coordinator-plan.md}). */
    public String plan() {
        return lookup.apply(PLAN).orElse("kb/plans/coordinator-plan.md");
    }

    /** The coordinator decision log, repo-relative (default {@code kb/reports/coordinator-decisions.tsv}). */
    public String decisions() {
        return lookup.apply(DECISIONS).orElse("kb/reports/coordinator-decisions.tsv");
    }

    /** The branch work lands on ({@code worktree.branch}, default {@code master}); the pushed checks look at {@code origin/<branch>}. */
    public String branch() {
        return lookup.apply(BRANCH).orElse("master");
    }

    /**
     * The next-action field whose {@code <field>: none} must carry a one-line reason ({@code coord.reason-field}); empty
     * (the default) checks no field.
     */
    public Optional<String> reasonField() {
        Optional<String> value = lookup.apply(REASON_FIELD);
        if (value.isPresent() && !value.get().matches("[A-Za-z][A-Za-z0-9_-]*")) {
            throw new Malformed(REASON_FIELD, value.get(), "a single word (letters, digits, - or _)");
        }
        return value;
    }

    /** The objectives document, repo-relative (default {@code kb/PROJECT_OBJECTIVES.md}). */
    public String objectives() {
        return lookup.apply(OBJECTIVES).orElse("kb/PROJECT_OBJECTIVES.md");
    }

    /** The roadmap document, repo-relative (default {@code kb/PROJECT_ROADMAP.md}). */
    public String roadmap() {
        return lookup.apply(ROADMAP).orElse("kb/PROJECT_ROADMAP.md");
    }

    /** The landed ledger, repo-relative (default {@code kb/plans/landed-ledger.tsv}). */
    public String ledger() {
        return lookup.apply(LEDGER).orElse("kb/plans/landed-ledger.tsv");
    }

    /**
     * The hard size limit of the coordinator plan in bytes (default 40000, about 10k tokens): the coordinator re-reads
     * the whole plan at every start and compaction, so an unbounded plan is an unbounded token cost.
     */
    public int planMaxBytes() {
        return count(PLAN_MAX_BYTES).orElse(40_000);
    }

    /** The most entries an add may leave once the backlog has been below this ({@link BacklogCap}); unset: no cap. */
    public OptionalInt backlogCap() {
        return count(BACKLOG_CAP);
    }

    public OptionalInt ownerUtilityCap() {
        return count(OWNER_UTILITY_CAP);
    }

    public OptionalInt toolingCap() {
        return count(TOOLING_CAP);
    }

    /** The ops lane's share of dispatches, a fraction from 0 to 1. */
    public OptionalDouble opsShare() {
        return fraction(OPS_SHARE, 1.0, "a fraction from 0 to 1");
    }

    /** Most expedite rows in flight at once; default 1. */
    public int expediteCap() {
        return count(EXPEDITE_CAP).orElse(1);
    }

    public OptionalInt fixedDateBufferDays() {
        return count(FIXED_DATE_BUFFER_DAYS);
    }

    public OptionalInt dispatchMax() {
        return count(DISPATCH_MAX);
    }

    /** The objective floor, a percentage from 0 to 100. */
    public OptionalDouble floorPercent() {
        return fraction(FLOOR_PERCENT, 100.0, "a percentage from 0 to 100");
    }

    public OptionalInt floorWindowDays() {
        return count(FLOOR_WINDOW_DAYS);
    }

    private OptionalInt count(String key) {
        Optional<String> value = lookup.apply(key);
        if (value.isEmpty()) {
            return OptionalInt.empty();
        }
        String text = value.get();
        if (!text.matches("\\d{1,6}")) {
            throw new Malformed(key, text, "a whole number of 0 or more");
        }
        return OptionalInt.of(Integer.parseInt(text));
    }

    private OptionalDouble fraction(String key, double max, String expected) {
        Optional<String> value = lookup.apply(key);
        if (value.isEmpty()) {
            return OptionalDouble.empty();
        }
        String text = value.get();
        if (!text.matches("\\d{1,3}(\\.\\d{1,6})?") || Double.parseDouble(text) > max) {
            throw new Malformed(key, text, expected);
        }
        return OptionalDouble.of(Double.parseDouble(text));
    }
}
