package com.loudsight.syn.core.coord;

import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The live-only rule as the commands that add to the coordinator plan apply it: the plan holds work in flight or handed
 * over, and questions pending the owner; anything else belongs in the {@link Backlog}. A mark inside a code span is
 * quoted text and does not count.
 */
final class LiveOnly {

    private static final String HANDED_OVER = "[handed-over]";
    private static final String OWNER = "[owner]";
    private static final String OWNER_GATE = "owner:";
    private static final Pattern CODE = Pattern.compile("`[^`]*`");
    /** A waiting mark; its group is the {@code ;}-separated gates. */
    private static final Pattern WAITING = Pattern.compile("\\[waiting:([^\\]]*)\\]");

    private LiveOnly() {
    }

    /** Whether an Open item with {@code text} may be in the plan. */
    static boolean item(String text) {
        String bare = unquoted(text);
        return bare.contains(HANDED_OVER) || bare.contains(OWNER)
                || WAITING.matcher(bare).results().anyMatch(mark -> onOwner(mark.group(1)));
    }

    /**
     * Whether the new row {@code line} may be in the plan of {@code table}: handed over, blocked by the owner, or what a
     * row already there is blocked by.
     */
    static boolean row(String line, String id, String blockedBy, CoordPlan.Table table) {
        return unquoted(line).contains(HANDED_OVER)
                || onOwner(blockedBy)
                || table.rows().stream()
                        .anyMatch(row -> parts(EntryRow.of(table, row).blockedBy()).anyMatch(id::equals));
    }

    /** Whether one of the {@code ;}-separated {@code gates} is {@code owner:}. */
    private static boolean onOwner(String gates) {
        return parts(gates).anyMatch(part -> part.regionMatches(true, 0, OWNER_GATE, 0, OWNER_GATE.length()));
    }

    private static Stream<String> parts(String blockedBy) {
        return Arrays.stream(blockedBy.replace("`", "").split(";", -1)).map(String::strip);
    }

    private static String unquoted(String text) {
        return CODE.matcher(text).replaceAll("");
    }
}
