package com.loudsight.syn.core.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Digests each worker (subagent) transcript of a Claude Code session into one small JSON object, so a coordinator round
 * can be judged without reading transcripts: did the worker claim {@code verify: pass} with no passing {@code mvn ...
 * verify} call behind it, how many calls were refused, what it cost in tokens and turns, and the habits that cost
 * rework ({@code mvn test}, {@code -DskipTests}, re-reading one file, compactions, a report without its {@code hooks:}
 * line), and what filled its context ({@link DigestContextSources}). Worker transcripts live at
 * {@code <transcripts>/<session>/subagents/agent-<id>.jsonl} with an {@code agent-<id>.meta.json} beside each. No LLM,
 * and no message text is kept except the first 200 characters of the final report and, redacted and cut, the command
 * or path of each of the largest tool results. This class holds the logic; a command shell supplies the options and
 * prints the returned lines.
 *
 * <p>A Maven call is a {@code mvn} or {@code syn build-run-locked} command. A verify passed when a foreground verify
 * call's {@code tool_result} is not an error, or when a backgrounded one's ({@code run_in_background}, or moved to the
 * background while running) {@code <task-notification>} names its call and says {@code (exit code 0)}; one the shell
 * backgrounds with a trailing {@code &} never passes. Limit: the check is per worker, not per module; any passing
 * verify counts. {@link VerifyCoverage} decides which {@code mvn test}
 * runs and pass claims that leaves unverified.
 */
public final class SessionDigest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int REPORT_HEAD = 200;
    /** Maven itself followed by a goal or option (a search for "mvn" runs nothing), or the {@code syn} command that runs it. */
    private static final Pattern MVN = Pattern.compile("(?<![.\\w-])mvnw?(?=\\s+([\"']?[-$]|[\\w.-]+:[\\w-]"
            + "|(clean|validate|initialize|compile|test-compile|test|package|verify|install|deploy|site)(?![\\w-])))"
            + "|\\bsyn\\s+build-run-locked\\b");
    private static final Pattern SHELL_BACKGROUNDED = Pattern.compile("(?<!&)&\\s*$");
    /** How the tool result of a call that is still running starts. */
    private static final Pattern STILL_RUNNING = Pattern.compile(
            "^Command (running in background with ID|was manually backgrounded|[^\\n]*moved to the background)");
    /** A passing {@code mvn install} runs the whole verify lifecycle, so it counts as a verification. */
    private static final Pattern VERIFY = Pattern.compile("\\b(verify|install)\\b");
    private static final double OUTPUT_WEIGHT = 5;
    private static final double WRITE_5M_WEIGHT = 1.25;
    private static final double WRITE_1H_WEIGHT = 2;
    private static final double READ_WEIGHT = 0.1;
    private static final double READ_WEIGHT_55 = 0.05;
    private static final Pattern FIVE_FIVE = Pattern.compile("(?i)(sonnet|opus)-5-5");
    private static final String UNKNOWN_MODEL = "unknown";
    private static final Pattern TEST_GOAL = Pattern.compile("(^|\\s)test(\\s|$)");
    private static final Pattern SKIP_TESTS = Pattern.compile("-DskipTests|-Dmaven\\.test\\.skip");
    private static final Pattern CLAIM = Pattern.compile(
            "(?<![-\\w])verify\\b[^\\n]*?\\b(pass|passed|passes|passing|green|succeeded|success)\\b"
                    + "|BUILD SUCCESS[^\\n]*?(?<![-\\w])verify\\b",
            Pattern.CASE_INSENSITIVE);
    /** What turns the words {@link #CLAIM} matched into a statement that nothing was verified, or that it failed. */
    private static final Pattern NO_CLAIM = Pattern.compile("\\b(not|cannot|BUILD FAILURE)\\b|\\bno\\W+verify\\b",
            Pattern.CASE_INSENSITIVE);
    static final String EARLIER_SESSIONS = "earlierSessions";
    private static final Pattern FACTS_LINE = Pattern.compile("(?im)^\\W*facts:[ \\t]*(.*)$");
    private static final Pattern FACTS_WRONG = Pattern.compile("(?i)\\bwrong\\b");
    private static final Pattern HOOKS_LINE =Pattern.compile("(?im)^\\W*hooks:");
    private static final Pattern NOTIFIED_CALL = Pattern.compile("<tool-use-id>([^<]+)</tool-use-id>");
    private static final String NOTIFICATION_END = "</task-notification>";
    private static final Pattern NOTIFICATION_SPLIT = Pattern.compile(Pattern.quote(NOTIFICATION_END));
    private static final String HANDBACK = "SubagentHandback";
    private static final Set<String> EDIT_TOOLS = Set.of("Edit", "Write", "MultiEdit");
    /** A commit SHA in a report: 7 to 40 hex digits holding at least one digit, so words such as "defaced" do not match. */
    private static final Pattern SHA = Pattern.compile("\\b(?=[0-9a-f]*[0-9])[0-9a-f]{7,40}\\b");
    private static final String VERIFY_PASSED = "verifyPassed";
    private static final String VERIFY_BACKGROUND = "verifyBackground";
    private static final String DENIALS = "denials";
    private static final String HOOK_BLOCKS = "hookBlocks";
    private static final String HOOK_MESSAGES = "hookMessages";
    private static final String MVN_TEST = "mvnTest";
    private static final String SKIP_TESTS_FIELD = "skipTests";
    private static final String COMPACTIONS = "compactions";
    private static final String READ_CALLS = "readCalls";
    private static final String MALFORMED = "malformedLines";

    private SessionDigest() {
    }

    /** The session directories of {@code dir} that have workers and whose name starts with {@code prefix}, sorted. */
    public static List<Path> sessions(Path dir, String prefix) {
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(path -> String.valueOf(path.getFileName()).startsWith(prefix))
                    .filter(path -> Files.isDirectory(path.resolve("subagents")))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Digests every worker of {@code sessions}, writing each under {@code target} unless it is null (dry run). */
    public static List<ObjectNode> digestAll(List<Path> sessions, LocalDate from, @Nullable Path target) {
        return digestAll(sessions, "", from, target);
    }

    /**
     * Digests each worker of {@code sessions} once. A resumed session carries a worker's transcript on in its own session
     * directory, so one worker's segments are read as one, oldest first, under the newest segment's session; the others are
     * named in {@code earlierSessions}. Kept are the workers with a segment changed on or after {@code from} and a segment
     * in a session whose name starts with {@code prefix}. Each is written under {@code target} unless it is null (dry run).
     */
    public static List<ObjectNode> digestAll(List<Path> sessions, String prefix, LocalDate from, @Nullable Path target) {
        List<ObjectNode> digests = new ArrayList<>();
        for (List<Path> segments : TranscriptFiles.workerSegments(sessions)) {
            if (segments.stream().allMatch(file -> TranscriptFiles.modifiedBefore(file, from))
                    || segments.stream().noneMatch(file -> TranscriptFiles.session(file).startsWith(prefix))) {
                continue;
            }
            ObjectNode digest = digest(TranscriptFiles.session(segments.get(segments.size() - 1)), segments);
            digests.add(digest);
            if (target != null) {
                write(target, digest);
            }
        }
        return digests;
    }

    /**
     * For a caller that digests one segment at a time: clears {@code claimWithoutVerify} on those of {@code digests} whose
     * worker, its segments in {@code sessions} read as one transcript, has a passing verify. Token counts are untouched.
     */
    public static void judgeResumed(List<ObjectNode> digests, List<Path> sessions) {
        List<ObjectNode> flagged = digests.stream().filter(digest -> digest.path("claimWithoutVerify").asBoolean()).toList();
        if (flagged.isEmpty()) {
            return;
        }
        for (List<Path> segments : TranscriptFiles.workerSegments(sessions)) {
            String name = String.valueOf(segments.get(0).getFileName());
            List<String> owners = segments.stream().map(TranscriptFiles::session).toList();
            List<ObjectNode> own = flagged.stream()
                    .filter(digest -> name.equals("agent-" + digest.path("agent").asString("") + ".jsonl")
                            && owners.contains(digest.path("session").asString("")))
                    .toList();
            if (segments.size() > 1 && !own.isEmpty()
                    && digest(owners.get(owners.size() - 1), segments).path(VERIFY_PASSED).asInt() > 0) {
                own.forEach(digest -> digest.put("claimWithoutVerify", false));
            }
        }
    }

    private static void write(Path target, ObjectNode digest) {
        Path dir = target.resolve(digest.path("session").asString(""));
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(digest.path("agent").asString("") + ".json"),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(digest) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Running totals of one worker transcript. */
    private static final class Tally {
        final Set<String> messages = new HashSet<>();
        final Set<String> verifyCalls = new HashSet<>();
        /** Background verify calls still waiting for their task notification. */
        final Set<String> backgroundVerifyCalls = new HashSet<>();
        final VerifyCoverage coverage = new VerifyCoverage();
        final Map<String, Integer> reads = new HashMap<>();
        long input;
        long output;
        long cacheRead;
        long cacheCreate;
        long peak;
        /** Per model: {weighted tokens, raw tokens}. */
        final Map<String, double[]> byModel = new TreeMap<>();
        /** Event counts by their digest field name ({@code denials}, {@code mvnTest}, ...). */
        final Map<String, Integer> counts = new HashMap<>();
        String model = "";
        final DigestContextSources sources = new DigestContextSources();
        /** The last assistant text or hand-back message; reset when a later block is any other tool call. */
        String report = "";
        boolean reportFound;
        @Nullable Instant first;
        @Nullable Instant last;
        /** Distinct tool call ids seen so far; their count and the context size are kept when the first Edit/Write call is made. */
        final Set<String> callIds = new HashSet<>();
        int callsBeforeFirstEdit = -1;
        long ctxAtFirstEdit;
        /** Context size (input plus cache read plus cache create) of the assistant message being tallied. */
        long messageContext;

        void add(String field) {
            counts.merge(field, 1, Integer::sum);
        }

        int count(String field) {
            return counts.getOrDefault(field, 0);
        }
    }

    /** The digest of one worker transcript, streamed line by line; message text other than the report is never kept. */
    public static ObjectNode digest(String sessionId, Path file) {
        return digest(sessionId, List.of(file));
    }

    /** One digest of a worker's transcript segments, oldest first; a record that a later segment repeats counts once. */
    private static ObjectNode digest(String sessionId, List<Path> segments) {
        Tally tally = new Tally();
        String name = String.valueOf(segments.get(0).getFileName());
        String agent = name.substring("agent-".length(), name.length() - ".jsonl".length());
        JsonNode meta = MAPPER.createObjectNode();
        Set<String> records = new HashSet<>();
        for (Path file : segments) {
            tally(tally, file, records);
            JsonNode found = meta(file.resolveSibling("agent-" + agent + ".meta.json"));
            meta = found.isEmpty() ? meta : found;
        }
        ObjectNode entry = entryOf(sessionId, agent, meta, tally);
        List<String> earlier = segments.stream().map(TranscriptFiles::session).distinct()
                .filter(session -> segments.size() > 1 && !session.equals(sessionId)).toList();
        if (!earlier.isEmpty()) {
            var array = entry.putArray(EARLIER_SESSIONS);
            earlier.forEach(array::add);
        }
        return entry;
    }

    private static void tally(Tally tally, Path file, Set<String> records) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = SessionLedger.parse(line);
                if (node == null) {
                    tally.add(MALFORMED);
                    continue;
                }
                String record = node.path("uuid").asString("");
                if (record.isEmpty() || records.add(record)) {
                    tallyLine(tally, node);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonNode meta(Path file) {
        if (!Files.isRegularFile(file)) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = SessionLedger.parse(Files.readString(file, StandardCharsets.UTF_8));
            return node == null ? MAPPER.createObjectNode() : node;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void tallyLine(Tally tally, JsonNode node) {
        tallyTime(tally, SessionLedger.timestamp(node));
        switch (node.path("type").asString("")) {
            case "assistant" -> tallyAssistant(tally, node);
            case "user" -> tallyUser(tally, node);
            case "system" -> tallySystem(tally, node);
            case "attachment" -> tallyAttachment(tally, node);
            default -> {
                // api-request copies and other bookkeeping lines carry no calls of their own.
            }
        }
    }

    private static void tallyTime(Tally tally, @Nullable Instant at) {
        if (at != null) {
            tally.first = tally.first == null || at.isBefore(tally.first) ? at : tally.first;
            tally.last = tally.last == null || at.isAfter(tally.last) ? at : tally.last;
        }
    }

    private static void tallyUser(Tally tally, JsonNode node) {
        JsonNode content = node.path("message").path("content");
        tallyResults(tally, content);
        tallyNotifications(tally, content.isString() ? content.asString("") : "");
    }

    private static void tallySystem(Tally tally, JsonNode node) {
        if ("compact_boundary".equals(node.path("subtype").asString(""))) {
            tally.add(COMPACTIONS);
        }
    }

    private static void tallyAttachment(Tally tally, JsonNode node) {
        JsonNode attachment = node.path("attachment");
        tally.sources.attachment(attachment);
        if (attachment.path("type").asString("").startsWith("hook_")) {
            tally.add(HOOK_MESSAGES);
        }
        tallyNotifications(tally, attachment.path("prompt").asString(""));
    }

    private static void tallyAssistant(Tally tally, JsonNode node) {
        JsonNode message = node.path("message");
        String model = message.path("model").asString("");
        if (tally.model.isEmpty() && !model.isEmpty() && !model.startsWith("<")) {
            tally.model = model;
        }
        JsonNode messageUsage = message.path("usage");
        tally.messageContext = messageUsage.path("input_tokens").asLong(0) + messageUsage.path("cache_read_input_tokens").asLong(0)
                + messageUsage.path("cache_creation_input_tokens").asLong(0);
        String id = message.path("id").asString("");
        if (!id.isEmpty() && tally.messages.add(id)) {
            tallyUsage(tally, message.path("usage"), usageModel(model));
        }
        JsonNode content = message.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                tallyBlock(tally, block);
            }
        }
    }

    private static String usageModel(String model) {
        return model.isEmpty() || model.startsWith("<") ? UNKNOWN_MODEL : model;
    }

    private static void tallyUsage(Tally tally, JsonNode usage, String model) {
        long input = usage.path("input_tokens").asLong(0);
        long read = usage.path("cache_read_input_tokens").asLong(0);
        long create = usage.path("cache_creation_input_tokens").asLong(0);
        long output = usage.path("output_tokens").asLong(0);
        tally.input += input;
        tally.output += output;
        tally.cacheRead += read;
        tally.cacheCreate += create;
        tally.peak = Math.max(tally.peak, input + read + create);
        tally.sources.context(input + read + create);
        JsonNode split = usage.path("cache_creation");
        long write1h = split.path("ephemeral_1h_input_tokens").asLong(0);
        long write5m = split.isMissingNode() ? create : Math.max(create - write1h, 0);
        double weighted = input + output * OUTPUT_WEIGHT + read * readWeight(model) + write5m * WRITE_5M_WEIGHT
                + write1h * WRITE_1H_WEIGHT;
        double[] totals = tally.byModel.computeIfAbsent(model, ignored -> new double[2]);
        totals[0] += weighted;
        totals[1] += (double) input + output + read + create;
    }

    /**
     * Cache-read weight: 0.05 on Sonnet 5.5 and Opus 5.5, 0.1 otherwise.
     */
    public static double readWeight(String model) {
        return FIVE_FIVE.matcher(model).find() ? READ_WEIGHT_55 : READ_WEIGHT;
    }

    private static void tallyBlock(Tally tally, JsonNode block) {
        String type = block.path("type").asString("");
        if ("text".equals(type)) {
            tally.report = block.path("text").asString("");
            tally.reportFound = true;
        } else if ("tool_use".equals(type)) {
            String tool = block.path("name").asString("");
            JsonNode params = block.path("input");
            tally.sources.call(block);
            if (tally.callIds.add(block.path("id").asString("")) && tally.callsBeforeFirstEdit < 0 && EDIT_TOOLS.contains(tool)) {
                tally.callsBeforeFirstEdit = tally.callIds.size() - 1;
                tally.ctxAtFirstEdit = tally.messageContext;
            }
            tally.reportFound = HANDBACK.equals(tool);
            tally.report = tally.reportFound ? params.path("message").asString("") : "";
            tallyTool(tally, tool, params, block.path("id").asString(""));
        }
    }

    private static void tallyTool(Tally tally, String tool, JsonNode params, String callId) {
        if ("Bash".equals(tool)) {
            tallyBash(tally, params, callId);
        } else if ("Read".equals(tool)) {
            tally.add(READ_CALLS);
            tally.reads.merge(params.path("file_path").asString(""), 1, Integer::sum);
        } else if (EDIT_TOOLS.contains(tool)) {
            tally.coverage.edited(params.path("file_path").asString(""));
        }
    }

    private static void tallyBash(Tally tally, JsonNode params, String callId) {
        String command = params.path("command").asString("");
        tally.coverage.bash(command);
        if (!MVN.matcher(command).find()) {
            return;
        }
        tally.coverage.maven();
        if (SKIP_TESTS.matcher(command).find()) {
            tally.add(SKIP_TESTS_FIELD);
        }
        if (VERIFY.matcher(command).find()) {
            tally.coverage.verifyStarted(callId);
            if (params.path("run_in_background").asBoolean(false)) {
                tally.add(VERIFY_BACKGROUND);
                tally.backgroundVerifyCalls.add(callId);
            } else if (SHELL_BACKGROUNDED.matcher(command).find()) {
                tally.add(VERIFY_BACKGROUND);
            } else {
                tally.verifyCalls.add(callId);
            }
        } else if (TEST_GOAL.matcher(command).find()) {
            tally.coverage.test();
        }
    }

    private static void tallyResults(Tally tally, JsonNode content) {
        if (!content.isArray()) {
            return;
        }
        for (JsonNode block : content) {
            if ("tool_result".equals(block.path("type").asString(""))) {
                tallyResult(tally, block);
            }
        }
    }

    private static void tallyResult(Tally tally, JsonNode block) {
        tally.sources.result(block);
        boolean error = block.path("is_error").asBoolean(false);
        String callId = block.path("tool_use_id").asString("");
        if (tally.verifyCalls.remove(callId) && !error) {
            if (stillRunning(block.path("content"))) {
                tally.add(VERIFY_BACKGROUND);
                tally.backgroundVerifyCalls.add(callId);
            } else {
                tally.add(VERIFY_PASSED);
                tally.coverage.verifyPassed(callId);
            }
        }
        if (SessionLedger.denied(block)) {
            tally.add(DENIALS);
        } else if (error && block.path("content").toString().contains("hook error")) {
            tally.add(HOOK_BLOCKS);
        }
    }

    /** True when a tool result (a string or text blocks) says its command moved to the background. */
    private static boolean stillRunning(JsonNode content) {
        String text = content.isArray() ? content.path(0).path("text").asString("") : content.asString("");
        return STILL_RUNNING.matcher(text).find();
    }

    /**
     * A background verify passed when its {@code <task-notification>} (a queued-command attachment or a plain user turn)
     * names its call in {@code <tool-use-id>} and says {@code (exit code 0)}; each notification is judged on its own text.
     */
    private static void tallyNotifications(Tally tally, String text) {
        if (tally.backgroundVerifyCalls.isEmpty() || !text.contains(NOTIFICATION_END)) {
            return;
        }
        for (String notification : NOTIFICATION_SPLIT.splitAsStream(text).toList()) {
            Matcher call = NOTIFIED_CALL.matcher(notification);
            if (call.find() && notification.contains("(exit code 0)") && tally.backgroundVerifyCalls.remove(call.group(1))) {
                tally.add(VERIFY_PASSED);
                tally.coverage.verifyPassed(call.group(1));
            }
        }
    }

    /** True when a final report says the verify passed. */
    public static boolean claimsVerifyPass(String report) {
        return CLAIM.matcher(report).results().anyMatch(match -> !NO_CLAIM.matcher(match.group()).find());
    }

    /** True when a {@code facts:} line reports a wrong fact ({@code wrong <id>: <evidence>}). */
    public static boolean factsWrong(String line) {
        return FACTS_WRONG.matcher(line).find();
    }

    /** The text after the report's {@code facts:} label, or the empty string when it has none. */
    public static String factsLine(String report) {
        Matcher matcher = FACTS_LINE.matcher(report);
        return matcher.find() ? matcher.group(1).strip() : "";
    }

    private static ObjectNode entryOf(String sessionId, String agent, JsonNode meta, Tally tally) {
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("session", sessionId);
        entry.put("agent", agent);
        entry.put("agentType", meta.path("agentType").asString(""));
        entry.put("description", meta.path("description").asString(""));
        entry.put("model", tally.model.isEmpty() ? meta.path("model").asString("") : tally.model);
        entry.put("turns", tally.messages.size());
        ObjectNode tokens = entry.putObject("tokens");
        tokens.put("input", tally.input);
        tokens.put("output", tally.output);
        tokens.put("cacheRead", tally.cacheRead);
        tokens.put("cacheCreate", tally.cacheCreate);
        tokens.put("total", tally.input + tally.output + tally.cacheRead + tally.cacheCreate);
        entry.put("weighted", Math.round(tally.byModel.values().stream().mapToDouble(totals -> totals[0]).sum()));
        ObjectNode byModel = entry.putObject("byModel");
        tally.byModel.forEach((model, totals) -> {
            ObjectNode node = byModel.putObject(model);
            node.put("weighted", Math.round(totals[0]));
            node.put("tokens", Math.round(totals[1]));
        });
        entry.put("peakContext", tally.peak);
        Instant first = tally.first;
        Instant last = tally.last;
        entry.put("firstAt", first == null ? "" : first.toString());
        entry.put("lastAt", last == null ? "" : last.toString());
        entry.put("wallClockSec", first == null || last == null ? 0 : Duration.between(first, last).toSeconds());
        String report = tally.report;
        boolean found = tally.reportFound;
        boolean claims = found && claimsVerifyPass(report);
        entry.put("claimsVerifyPass", claims);
        entry.put(VERIFY_PASSED, tally.count(VERIFY_PASSED));
        entry.put(VERIFY_BACKGROUND, tally.count(VERIFY_BACKGROUND));
        entry.put("claimWithoutVerify", claims && tally.coverage.claimUnbacked(report));
        for (String field : List.of(DENIALS, HOOK_BLOCKS, HOOK_MESSAGES, SKIP_TESTS_FIELD, COMPACTIONS)) {
            entry.put(field, tally.count(field));
        }
        entry.put(MVN_TEST, tally.coverage.unverifiedTests());
        putReads(entry, tally);
        entry.put(MALFORMED, tally.count(MALFORMED));
        entry.put("reportFound", found);
        putReportLines(entry, report, found);
        entry.put("reportHead", report.substring(0, Math.min(REPORT_HEAD, report.length())));
        entry.put("callsBeforeFirstEdit", tally.callsBeforeFirstEdit);
        entry.put("ctxAtFirstEdit", tally.ctxAtFirstEdit);
        var shas = entry.putArray("reportShas");
        SHA.matcher(report).results().map(match -> match.group()).distinct().forEach(shas::add);
        tally.sources.into(entry);
        return entry;
    }

    /** The "context sources" block: the costliest {@code top} workers by weighted tokens with their {@code sources} largest results. */
    public static List<String> sourcesLines(List<ObjectNode> digests, int top, int sources) {
        List<String> lines = new ArrayList<>();
        lines.add("context sources, costliest workers by weighted tokens first:");
        digests.stream().sorted(Comparator.comparingLong((ObjectNode d) -> d.path("weighted").asLong()).reversed())
                .limit(Math.max(top, 1))
                .forEach(d -> lines.addAll(DigestContextSources.lines(d, sources)));
        lines.add(DigestContextSources.toolUse(digests));
        return lines;
    }

    /** The required report lines ({@code hooks:}, {@code facts:}): which are missing, and the facts text. */
    private static void putReportLines(ObjectNode entry, String report, boolean found) {
        entry.put("missingHooksLine", found && !HOOKS_LINE.matcher(report).find());
        String facts = factsLine(report);
        entry.put("missingFactsLine", found && !FACTS_LINE.matcher(report).find());
        entry.put("factsLine", facts);
        entry.put("factsWrong", factsWrong(facts));
    }

    private static void putReads(ObjectNode entry, Tally tally) {
        String mostRead = "";
        int mostCount = 0;
        for (Map.Entry<String, Integer> read : tally.reads.entrySet()) {
            if (read.getValue() > mostCount || (read.getValue() == mostCount && read.getKey().compareTo(mostRead) < 0)) {
                mostRead = read.getKey();
                mostCount = read.getValue();
            }
        }
        entry.put(READ_CALLS, tally.count(READ_CALLS));
        entry.put("repeatedReads", tally.count(READ_CALLS) - tally.reads.size());
        entry.put("mostReadFile", mostRead);
        entry.put("mostReadCount", mostCount);
    }

    /**
     * The one-screen table: a totals line, one line per session and per model, then a row per worker (most tokens first,
     * at most {@code top}). {@code where} is the parenthesised note on the totals line.
     */
    public static List<String> tableLines(List<ObjectNode> digests, int top, String where) {
        List<String> lines = new ArrayList<>();
        long claims = digests.stream().filter(d -> d.path("claimWithoutVerify").asBoolean()).count();
        int denials = digests.stream().mapToInt(d -> d.path("denials").asInt()).sum();
        long tokens = digests.stream().mapToLong(d -> d.path("tokens").path("total").asLong()).sum();
        lines.add(String.format(Locale.ROOT, "%d workers, tokens %s, claim-no-verify: %d, denials: %d (%s)",
                digests.size(), SessionUsage.tokens(tokens), claims, denials, where));
        if (digests.isEmpty()) {
            return lines;
        }
        summaries(lines, digests);
        lines.add("agent     turns  tokens  weighted  cache-rd    peak  deny hook cnv mvnT cmp rpt  facts  description");
        digests.stream().sorted(Comparator.comparingLong((ObjectNode d) -> d.path("tokens").path("total").asLong()).reversed())
                .limit(Math.max(top, 1)).forEach(d -> lines.add(row(d)));
        return lines;
    }

    /**
     * One line per session (weighted tokens first, raw beside it, each model's share of the weighted total), then one line
     * per model across everything shown. Covers every subagent transcript: workers, verifiers, deployers.
     */
    private static void summaries(List<String> lines, List<ObjectNode> digests) {
        Map<String, List<ObjectNode>> bySession = new TreeMap<>();
        for (ObjectNode digest : digests) {
            bySession.computeIfAbsent(digest.path("session").asString(""), ignored -> new ArrayList<>()).add(digest);
        }
        bySession.forEach((session, list) -> {
            Map<String, long[]> models = modelTotals(list);
            lines.add(String.format(Locale.ROOT, "session %s: weighted %s (raw %s), %d agents; %s", session,
                    SessionUsage.tokens(weightedOf(models)), SessionUsage.tokens(rawOf(models)), list.size(),
                    shares(models)));
        });
        Map<String, long[]> all = modelTotals(digests);
        all.forEach((model, totals) -> lines.add(String.format(Locale.ROOT, "model %s: weighted %s (raw %s), %s of weighted",
                model, SessionUsage.tokens(totals[0]), SessionUsage.tokens(totals[1]), percent(totals[0], weightedOf(all)))));
    }

    /** Per model across {@code digests}: {weighted, raw}. */
    public static Map<String, long[]> modelTotals(List<ObjectNode> digests) {
        Map<String, long[]> models = new TreeMap<>();
        for (ObjectNode digest : digests) {
            for (Map.Entry<String, JsonNode> model : digest.path("byModel").properties()) {
                long[] totals = models.computeIfAbsent(model.getKey(), ignored -> new long[2]);
                totals[0] += model.getValue().path("weighted").asLong();
                totals[1] += model.getValue().path("tokens").asLong();
            }
        }
        return models;
    }

    private static long weightedOf(Map<String, long[]> models) {
        return models.values().stream().mapToLong(totals -> totals[0]).sum();
    }

    private static long rawOf(Map<String, long[]> models) {
        return models.values().stream().mapToLong(totals -> totals[1]).sum();
    }

    private static String percent(long part, long whole) {
        return whole == 0 ? "0%" : String.format(Locale.ROOT, "%d%%", Math.round(100.0 * part / whole));
    }

    private static String shares(Map<String, long[]> models) {
        long whole = weightedOf(models);
        return models.entrySet().stream().map(model -> model.getKey() + " " + percent(model.getValue()[0], whole))
                .collect(Collectors.joining(", "));
    }

    /** WRONG when the worker reported a wrong fact, none when its report lacks the line, - without a report. */
    private static String factsCell(JsonNode d) {
        if (!d.path("reportFound").asBoolean()) {
            return "-";
        }
        if (d.path("factsWrong").asBoolean()) {
            return "WRONG";
        }
        return d.path("missingFactsLine").asBoolean() ? "none" : "ok";
    }

    private static String row(JsonNode d) {
        String agent = d.path("agent").asString("");
        String description = d.path("description").asString("");
        return String.format(Locale.ROOT, "%-8s  %5d  %6s  %8s  %8s  %6s  %4d %4d %3s %4d %3d %-4s %-5s  %s",
                agent.substring(0, Math.min(8, agent.length())), d.path("turns").asInt(),
                SessionUsage.tokens(d.path("tokens").path("total").asLong()),
                SessionUsage.tokens(d.path("weighted").asLong()),
                SessionUsage.tokens(d.path("tokens").path("cacheRead").asLong()),
                SessionUsage.tokens(d.path("peakContext").asLong()), d.path("denials").asInt(),
                d.path("hookBlocks").asInt(), d.path("claimWithoutVerify").asBoolean() ? "YES" : "-", d.path("mvnTest").asInt(),
                d.path("compactions").asInt(), d.path("reportFound").asBoolean() ? "ok" : "none",
                factsCell(d), description.substring(0, Math.min(40, description.length())));
    }
}
