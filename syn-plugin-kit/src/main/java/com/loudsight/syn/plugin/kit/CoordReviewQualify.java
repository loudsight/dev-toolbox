package com.loudsight.syn.plugin.kit;

import com.loudsight.syn.core.SynConfig;
import com.loudsight.syn.core.session.SessionUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * Which findings of a review are worth the owner's attention. A review raises an item only for (a) a session over the
 * stop rule, (b) a worker flag tied to specific sessions that recurs and for which a concrete rule change can be named,
 * or (c) a measured per-session regression against the last reviews. Packet-wide counters (hook blocks, peak context)
 * never qualify alone. Everything else is auto-accepted by {@link CoordReviewPrevious}. Pure over its inputs.
 */
final class CoordReviewQualify {

    static final String FACTOR_KEY = "review.regression-factor";
    static final String REVIEWS_KEY = "review.regression-reviews";
    static final String FLAG_REPEAT_KEY = "review.flag-repeat-sessions";
    static final String DENIALS_KEY = "review.denials-min";
    static final double DEFAULT_FACTOR = 1.5;
    static final int DEFAULT_REVIEWS = 3;
    static final int DEFAULT_FLAG_REPEAT = 3;
    static final int DEFAULT_DENIALS = 5;
    /** Header plus items never exceed this many lines. */
    static final int MAX_LINES = 10;
    private static final int ID_LENGTH = 8;

    private CoordReviewQualify() {
    }

    /** The thresholds: {@code threshold} null means the stop rule is off. */
    record Settings(@Nullable Long threshold, double factor, int reviews, int flagRepeat, int denialsMin) {

        static Settings of(SynConfig config) {
            return of(key -> config.get(key).orElse(null));
        }

        static Settings of(Function<String, @Nullable String> get) {
            return new Settings(CoordReviewExtras.threshold(get.apply(CoordReviewExtras.THRESHOLD_KEY)),
                    positive(get.apply(FACTOR_KEY), DEFAULT_FACTOR), (int) positive(get.apply(REVIEWS_KEY), DEFAULT_REVIEWS),
                    (int) positive(get.apply(FLAG_REPEAT_KEY), DEFAULT_FLAG_REPEAT), (int) positive(get.apply(DENIALS_KEY), DEFAULT_DENIALS));
        }

        private static double positive(@Nullable String value, double fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            try {
                double parsed = Double.parseDouble(value.strip());
                return parsed > 0 ? parsed : fallback;
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }

    /** The qualifying items, one line each (id, number, proposed action); empty when nothing qualifies. */
    static List<String> items(Settings settings, List<ObjectNode> digests, List<String[]> priorRows) {
        Map<String, Long> perSession = CoordReviewExtras.weightedBySession(digests);
        List<String> items = new ArrayList<>();
        items.addAll(overStopRule(settings, perSession));
        items.addAll(flags(settings, digests));
        items.addAll(regression(settings, perSession, priorRows));
        return items;
    }

    private static List<String> overStopRule(Settings settings, Map<String, Long> perSession) {
        Long limit = settings.threshold();
        if (limit == null) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        perSession.forEach((id, weighted) -> {
            if (weighted > limit) {
                lines.add(String.format(Locale.ROOT, "stop rule: %s %s > %s weighted; propose: reject, split that session's slices before re-dispatch",
                        shortId(id), SessionUsage.tokens(weighted), SessionUsage.tokens(limit)));
            }
        });
        return List.copyOf(lines);
    }

    private static List<String> flags(Settings settings, List<ObjectNode> digests) {
        Map<String, Integer> claims = new TreeMap<>();
        Map<String, Integer> denials = new TreeMap<>();
        for (ObjectNode d : digests) {
            String id = d.path("session").asString("");
            if (d.path("claimWithoutVerify").asBoolean()) {
                claims.merge(id, 1, Integer::sum);
            }
            int denied = d.path("denials").asInt();
            if (denied > 0) {
                denials.merge(id, denied, Integer::sum);
            }
        }
        denials.values().removeIf(count -> count < settings.denialsMin());
        List<String> lines = new ArrayList<>();
        if (claims.size() >= settings.flagRepeat()) {
            lines.add(String.format(Locale.ROOT, "claim-no-verify in %d sessions (%s); propose: coordinator bounces a handback with no verify result line",
                    claims.size(), ids(claims)));
        }
        if (denials.size() >= settings.flagRepeat()) {
            lines.add(String.format(Locale.ROOT, "denials >= %d in %d sessions (%s); propose: add the denied command to the worker prompt's do-not list",
                    settings.denialsMin(), denials.size(), ids(denials)));
        }
        return lines;
    }

    private static String ids(Map<String, Integer> sessions) {
        return sessions.keySet().stream().limit(5).map(CoordReviewQualify::shortId).reduce((a, b) -> a + ", " + b).orElse("");
    }

    private static List<String> regression(Settings settings, Map<String, Long> perSession, List<String[]> priorRows) {
        List<Long> recent = CoordReviewExtras.recentPerSession(priorRows, settings.reviews());
        long mean = recent.isEmpty() ? 0 : recent.stream().mapToLong(Long::longValue).sum() / recent.size();
        if (mean <= 0 || perSession.isEmpty()) {
            return List.of();
        }
        long now = perSession.values().stream().mapToLong(Long::longValue).sum() / perSession.size();
        if (now <= settings.factor() * mean) {
            return List.of();
        }
        String top = perSession.entrySet().stream().max(Map.Entry.comparingByValue()).map(e -> shortId(e.getKey()) + " " + SessionUsage.tokens(e.getValue()))
                .orElse("");
        return List.of(String.format(Locale.ROOT, "regression: %s/session vs mean %s of last %d reviews (x%.1f, limit x%.1f); top %s; propose: find the "
                + "dominant session and add a dispatch rule", SessionUsage.tokens(now), SessionUsage.tokens(mean), recent.size(), (double) now / mean,
                settings.factor(), top));
    }

    private static String shortId(String id) {
        return id.substring(0, Math.min(ID_LENGTH, id.length()));
    }
}
