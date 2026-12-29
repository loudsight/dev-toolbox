package com.loudsight.syn.core.session;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which of one worker's {@code mvn test} runs and source changes a passing verify covers, fed in transcript order.
 *
 * <p>A source change is an Edit/Write of a Java file, a POM or a file under {@code src/main} or {@code src/test}, or a
 * Bash command that visibly writes or stages one; scratchpad copies are not sources. An {@code mvn test} run is
 * unverified unless a passing verify started after it, or one already covered every source change made before it.
 *
 * <p>A pass claim is judged only for a worker that had something to verify (it ran {@code mvn} or changed a source),
 * or whose report states its own {@code mvn} verify result on a line of its own: reviewers quote other workers' results.
 */
final class VerifyCoverage {

    private static final Pattern SOURCE = Pattern.compile("\\.java\\b|\\bpom\\.xml\\b|\\bsrc/(main|test)/");
    /** Commands that change sources whether or not they name one. */
    private static final Pattern APPLIES = Pattern.compile("\\bgit\\b[^|;&\\n]*\\s(apply|am|cherry-pick)\\b|\\bpatch\\s+-");
    /** Commands that change sources when they name one. */
    private static final Pattern WRITES = Pattern.compile("\\b(sed|perl)\\b[^|;&\\n]*\\s-[a-zA-Z]*i|\\bgit\\b[^|;&\\n]*\\sadd\\b"
            + "|>\\s*[^\\s;|&]*(\\.java|pom\\.xml)\\b|\\.write\\(|write_text\\(|\\b(cp|mv|tee)\\s");
    private static final Pattern OWN_CLAIM = Pattern.compile(
            "(?im)^\\W*(verify\\b[^\\n]*?\\b(mvn|build-run-locked)\\b|(mvn\\b|(scripts/)?syn\\s+build-run-locked\\b)[^\\n]*?\\bverify\\b)"
                    + "[^\\n]*?\\b(pass|passed|passes|passing|green|succeeded|success)\\b");

    /** Per verify call not yet judged: the unverified test runs and source changes made before it. */
    private final Map<String, int[]> calls = new HashMap<>();
    private int tests;
    private int coveredTests;
    private int changes;
    private int verifiedChanges;
    private boolean verified;
    private boolean ranMaven;

    void edited(String file) {
        if (SOURCE.matcher(file).find() && !file.contains("/scratchpad/")) {
            changes++;
        }
    }

    void bash(String command) {
        if (APPLIES.matcher(command).find() || (SOURCE.matcher(command).find() && WRITES.matcher(command).find())) {
            changes++;
        }
    }

    void maven() {
        ranMaven = true;
    }

    void verifyStarted(String callId) {
        calls.put(callId, new int[] {tests, changes});
    }

    void verifyPassed(String callId) {
        int[] before = calls.remove(callId);
        if (before != null) {
            verified = true;
            coveredTests = Math.max(coveredTests, before[0]);
            verifiedChanges = Math.max(verifiedChanges, before[1]);
        }
    }

    void test() {
        if (!verified || changes > verifiedChanges) {
            tests++;
        }
    }

    int unverifiedTests() {
        return tests - coveredTests;
    }

    /** True when the report's pass claim is one this worker had to back with a passing verify, and none did. */
    boolean claimUnbacked(String report) {
        return !verified && (ranMaven || changes > 0 || OWN_CLAIM.matcher(report).find());
    }
}
