package com.loudsight.syn.plugin.kit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The owner's verdict on a review, kept in the review ledger as {@code reviewedAt, session, decision, accept|reject,
 * note}. A decision row is not a review: {@link CoordReviewPrevious} ignores it for due, skip and comparison.
 */
final class CoordReviewDecision {

    static final String MARKER = "decision";
    private static final List<String> VERDICTS = List.of("accept", "reject");

    private CoordReviewDecision() {
    }

    static boolean isDecision(String... row) {
        return row.length >= 3 && MARKER.equals(row[2]);
    }

    static boolean validVerdict(String verdict) {
        return VERDICTS.contains(verdict.toLowerCase(Locale.ROOT));
    }

    /** The one ledgered session whose id starts with {@code prefix}, or null when none or several do. */
    static @Nullable String resolve(List<String[]> reviews, String prefix) {
        List<String> ids = reviews.stream().map(row -> row[1]).distinct().filter(id -> id.startsWith(prefix.strip())).toList();
        return ids.size() == 1 ? ids.getFirst() : null;
    }

    static void append(Path ledger, String session, String verdict, String note, Instant now) {
        String clean = note.replaceAll("[\\t\\r\\n]+", " ").strip();
        String row = String.format(Locale.ROOT, "%s\t%s\t%s\t%s\t%s%n", now, session, MARKER, verdict.toLowerCase(Locale.ROOT), clean);
        try {
            Files.createDirectories(Objects.requireNonNull(ledger.getParent()));
            Files.writeString(ledger, row, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
