package com.loudsight.syn.plugin.kit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Whether a worker's work landed: a commit SHA named in its final report ({@code reportShas} of the digest) is in the
 * git log, or sits on a "landed" row of the coordinator plan. A worker whose report names no SHA is not landed.
 */
final class CoordReviewLanded {

    private static final int LOG_LIMIT = 5000;

    private final List<String> hashes;
    private final List<String> landedPlanLines;

    private CoordReviewLanded(List<String> hashes, List<String> landedPlanLines) {
        this.hashes = hashes;
        this.landedPlanLines = landedPlanLines;
    }

    /** The commit hashes of {@code git log --all} in {@code repoRoot} (empty when git fails) and the landed rows of {@code plan}. */
    static CoordReviewLanded read(Path repoRoot, Path plan) {
        return new CoordReviewLanded(gitHashes(repoRoot), landedLines(plan));
    }

    static CoordReviewLanded of(List<String> hashes, List<String> landedPlanLines) {
        return new CoordReviewLanded(hashes, landedPlanLines);
    }

    /** "yes" when a SHA of the digest's report is in the git log or on a landed plan row, else "no". */
    String landed(ObjectNode digest) {
        for (JsonNode sha : digest.path("reportShas")) {
            String value = sha.asString("").toLowerCase(Locale.ROOT);
            if (!value.isEmpty() && (hashes.stream().anyMatch(hash -> hash.startsWith(value))
                    || landedPlanLines.stream().anyMatch(line -> line.contains(value)))) {
                return "yes";
            }
        }
        return "no";
    }

    private static List<String> gitHashes(Path repoRoot) {
        try {
            Process process = new ProcessBuilder("git", "log", "--all", "-n", String.valueOf(LOG_LIMIT), "--format=%H")
                    .directory(repoRoot.toFile()).redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            List<String> lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip).filter(Predicate.not(String::isEmpty)).toList();
            return process.waitFor() == 0 ? lines : List.of();
        } catch (IOException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    private static List<String> landedLines(Path plan) {
        if (!Files.isRegularFile(plan)) {
            return List.of();
        }
        try {
            return Files.readAllLines(plan, StandardCharsets.UTF_8).stream().map(line -> line.toLowerCase(Locale.ROOT))
                    .filter(line -> line.contains("landed")).toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}
