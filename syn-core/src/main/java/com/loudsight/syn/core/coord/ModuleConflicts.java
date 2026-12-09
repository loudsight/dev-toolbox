package com.loudsight.syn.core.coord;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whether two plan entries touch the same code, from their {@code modules} cells. A module is a repo-relative path:
 * two paths conflict when they are equal or one lies inside the other. The pseudo-modules {@code kb} (the separate
 * knowledge-base clone) and {@code host:<env>} (a deploy host) conflict only with themselves. Same-module rows are
 * sequenced, never dispatched together. Pure.
 */
public final class ModuleConflicts {

    private static final Pattern SEPARATOR = Pattern.compile("[,\\s]+");
    private static final String KB = "kb";
    private static final String HOST = "host:";

    private ModuleConflicts() {
    }

    /**
     * The modules in {@code cell}: comma- or blank-separated, backticks ignored, a leading {@code ./} and trailing
     * slashes dropped. Empty for an empty cell or {@code -}: such a row cannot be checked for conflicts.
     */
    public static List<String> parse(String cell) {
        String text = cell.replace("`", "").strip();
        if (text.isEmpty() || "-".equals(text)) {
            return List.of();
        }
        return Arrays.stream(SEPARATOR.split(text)).map(ModuleConflicts::normalise).filter(m -> !m.isEmpty()).toList();
    }

    private static String normalise(String module) {
        String text = module.startsWith("./") ? module.substring(2) : module;
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    /** Whether modules {@code a} and {@code b} conflict. */
    public static boolean conflict(String a, String b) {
        if (isPseudo(a) || isPseudo(b)) {
            return a.equals(b);
        }
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static boolean isPseudo(String module) {
        return KB.equals(module) || module.startsWith(HOST);
    }

    /** The first module of {@code mine} that conflicts with one of {@code theirs}, written {@code a} or {@code a ~ b}. */
    public static Optional<String> shared(List<String> mine, List<String> theirs) {
        for (String a : mine) {
            Optional<String> hit = theirs.stream().filter(b -> conflict(a, b)).findFirst();
            if (hit.isPresent()) {
                return Optional.of(a.equals(hit.get()) ? a : a + " ~ " + hit.get());
            }
        }
        return Optional.empty();
    }
}
