package com.loudsight.syn.core.coord;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A plan entry's {@code class} cell: its Kanban class of service. {@code enabler} advances a stated outcome objective
 * (revenue, audience, career or product), directly or by unblocking a step that does;
 * {@code expedite} jumps the queue (capped by {@code coord.expedite.cap}); {@code fixed-date due YYYY-MM-DD est Nd}
 * must start by its due date less its estimate and buffer; {@code owner-utility}, {@code ops} and {@code tooling}
 * are the capped lanes.
 */
public record EntryClass(Kind kind, @Nullable LocalDate due, int estimateDays) {

    private static final Pattern FIXED_DATE = Pattern.compile("^fixed-date due (\\d{4}-\\d{2}-\\d{2}) est (\\d{1,4})d$");

    /** The class tokens as written in the cell. */
    public enum Kind {
        ENABLER("enabler"), EXPEDITE("expedite"), FIXED_DATE("fixed-date"), OWNER_UTILITY("owner-utility"), OPS("ops"),
        TOOLING("tooling");

        private final String token;

        Kind(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }
    }

    /** The grammar, for messages. */
    public static final String GRAMMAR = "enabler | expedite | fixed-date due YYYY-MM-DD est Nd | owner-utility | ops | tooling";

    /** {@code cell} (backticks and surrounding blanks ignored) as a class, or empty when it does not match the grammar. */
    public static Optional<EntryClass> parse(String cell) {
        String text = cell.replace("`", "").strip();
        Matcher fixed = FIXED_DATE.matcher(text);
        if (fixed.matches()) {
            return fixedDate(fixed.group(1), fixed.group(2));
        }
        for (Kind kind : Kind.values()) {
            if (kind != Kind.FIXED_DATE && kind.token().equals(text)) {
                return Optional.of(new EntryClass(kind, null, 0));
            }
        }
        return Optional.empty();
    }

    private static Optional<EntryClass> fixedDate(String due, String estimate) {
        try {
            return Optional.of(new EntryClass(Kind.FIXED_DATE, LocalDate.parse(due), Integer.parseInt(estimate)));
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

    /** Whether the row must carry a {@code why} evidence cell: enabler and expedite rows must. */
    public boolean needsWhy() {
        return kind == Kind.ENABLER || kind == Kind.EXPEDITE;
    }

    /** The last day work may start: due less the estimate and {@code bufferDays}; only for fixed-date. */
    public Optional<LocalDate> latestStart(int bufferDays) {
        return due == null ? Optional.empty() : Optional.of(due.minusDays((long) estimateDays + bufferDays));
    }
}
