package com.loudsight.syn.core.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Appends one JSON line per Claude Code session to a session ledger file: date, session id, branch, tokens,
 * wall-clock, commits, touched files, oracle commands (a Bash call running {@code mvn ... verify|test} or
 * {@code syn deploy-check-*}, with its result), nudges (human turns after the first, approximate) with interrupt and
 * denial counts, and the subagent count. A session already in the ledger is skipped, and a line is never rewritten: a
 * correction is a new line. The caller supplies the ledger path; a {@code SessionEnd} hook passes the transcript path it
 * reads from its stdin ({@link #hookTranscript}), and {@link #backfill} records every transcript of a directory.
 */
public final class SessionLedger {

    /** At most this many distinct touched files are listed per session; {@code filesTotal} holds the true count. */
    private static final int MAX_FILES = 200;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern ORACLE = Pattern.compile("\\bmvn\\b.*\\b(verify|test)\\b|\\bsyn\\s+deploy-check-");
    private static final Pattern RELATIVE_DAYS = Pattern.compile("^(\\d+)d$");
    private static final Set<String> EDITS = Set.of("Edit", "Write", "MultiEdit", "NotebookEdit");
    private static final List<String> INJECTED_PREFIXES = List.of("<task-notification", "<system-reminder", "[SYSTEM NOTIFICATION",
            "<subagent", "[Subagent", "<command-name>", "<command-message>", "<command-args>", "<local-command-", "Caveat: The messages below",
            "Another Claude session sent a message", "This session is being continued from a previous conversation",
            "<bash-input>", "<bash-stdout>", "<bash-stderr>");
    private static final Set<String> SUBAGENT_TOOLS = Set.of("Agent", "Task");

    private SessionLedger() {
    }

    /** The transcript path named by a hook's JSON input, or null when it names none. */
    public static @Nullable Path hookTranscript(InputStream stdin) throws IOException {
        JsonNode input = MAPPER.readTree(new String(stdin.readAllBytes(), StandardCharsets.UTF_8));
        String path = input.path("transcript_path").asString("");
        return path.isEmpty() ? null : Path.of(path);
    }

    /**
     * The first day of a {@code --since} window: {@code Nd} before {@code today}, or an ISO date; {@link LocalDate#MIN}
     * when {@code since} is null.
     *
     * @throws IllegalArgumentException when {@code since} is neither form
     */
    public static LocalDate windowStart(@Nullable String since, LocalDate today) {
        if (since == null) {
            return LocalDate.MIN;
        }
        String value = since.strip();
        Matcher days = RELATIVE_DAYS.matcher(value);
        try {
            return days.matches() ? today.minusDays(Long.parseLong(days.group(1))) : LocalDate.parse(value);
        } catch (DateTimeParseException | NumberFormatException e) {
            throw new IllegalArgumentException("--since must be like 7d or 2026-10-01, not '" + since + "'", e);
        }
    }

    /** Records every transcript of {@code dir} not modified before {@code from} and not yet in the ledger; the number added. */
    public static int backfill(Path dir, Path target, LocalDate from) throws IOException {
        int added = 0;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(name -> name.toString().endsWith(".jsonl")).sorted().toList()) {
                if (!modifiedBefore(file, from) && record(file, target)) {
                    added++;
                }
            }
        }
        return added;
    }

    private static boolean modifiedBefore(Path file, LocalDate from) throws IOException {
        return Files.getLastModifiedTime(file).toInstant().atOffset(ZoneOffset.UTC).toLocalDate().isBefore(from);
    }

    /** Appends the session of {@code file} unless the ledger has it; true when a line was added. */
    public static boolean record(Path file, Path target) throws IOException {
        ObjectNode entry = summarize(file);
        String session = entry.path("session").asString("");
        if (session.isEmpty() || recorded(target).contains(session)) {
            return false;
        }
        Files.createDirectories(Objects.requireNonNull(target.toAbsolutePath().getParent()));
        Files.writeString(target, MAPPER.writeValueAsString(entry) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return true;
    }

    private static Set<String> recorded(Path target) throws IOException {
        Set<String> sessions = new HashSet<>();
        if (!Files.isRegularFile(target)) {
            return sessions;
        }
        for (String line : Files.readAllLines(target, StandardCharsets.UTF_8)) {
            try {
                sessions.add(MAPPER.readTree(line).path("session").asString(""));
            } catch (JacksonException ignored) {
                // A damaged line is never rewritten; it just does not count as a recorded session.
            }
        }
        return sessions;
    }

    /** Running totals of one transcript; the oracle nodes are mutated through {@code oracleByCall} after insertion. */
    private static final class Tally {
        final Set<String> seenMessages = new HashSet<>();
        final Set<String> files = new TreeSet<>();
        final Map<String, ObjectNode> oracleByCall = new HashMap<>();
        final ArrayNode oracles = MAPPER.createArrayNode();
        final Set<String> commitCalls = new HashSet<>();
        long input;
        long output;
        long cacheRead;
        long cacheCreate;
        int commits;
        int humanTurns;
        int interrupts;
        int denials;
        int subagents;
        String branch = "";
        @Nullable Instant first;
        @Nullable Instant last;
    }

    /** The ledger line for one transcript, streamed: transcripts reach 100 MB. */
    public static ObjectNode summarize(Path file) {
        String name = String.valueOf(file.getFileName());
        String session = name.endsWith(".jsonl") ? name.substring(0, name.length() - ".jsonl".length()) : name;
        Tally tally = new Tally();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                JsonNode node = parse(line);
                if (node != null) {
                    tallyEntry(tally, node);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return entryOf(session, tally);
    }

    /** One transcript line as JSON, or null when it is not valid JSON. */
    public static @Nullable JsonNode parse(String line) {
        try {
            return MAPPER.readTree(line);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static void tallyEntry(Tally tally, JsonNode node) {
        tallyTimeAndBranch(tally, node);
        JsonNode message = node.path("message");
        tallyUsage(tally, message);
        JsonNode content = message.path("content");
        String type = node.path("type").asString("");
        if ("assistant".equals(type) && content.isArray()) {
            for (JsonNode block : content) {
                if ("tool_use".equals(block.path("type").asString(""))) {
                    tallyToolUse(tally, node, block);
                }
            }
        } else if ("user".equals(type) && !node.path("isSidechain").asBoolean(false)) {
            boolean toolResult = tallyToolResults(tally, content);
            if (!toolResult && !node.path("isMeta").asBoolean(false) && !injected(content)) {
                tallyHumanTurn(tally, content);
            }
        }
    }

    private static void tallyTimeAndBranch(Tally tally, JsonNode node) {
        Instant at = timestamp(node);
        if (at != null) {
            tally.first = tally.first == null || at.isBefore(tally.first) ? at : tally.first;
            tally.last = tally.last == null || at.isAfter(tally.last) ? at : tally.last;
        }
        if (tally.branch.isEmpty()) {
            tally.branch = node.path("gitBranch").asString("");
        }
    }

    private static void tallyUsage(Tally tally, JsonNode message) {
        JsonNode usage = message.path("usage");
        String id = message.path("id").asString("");
        if (!usage.isMissingNode() && !id.isEmpty() && tally.seenMessages.add(id)) {
            tally.input += usage.path("input_tokens").asLong(0);
            tally.output += usage.path("output_tokens").asLong(0);
            tally.cacheRead += usage.path("cache_read_input_tokens").asLong(0);
            tally.cacheCreate += usage.path("cache_creation_input_tokens").asLong(0);
        }
    }

    private static void tallyToolUse(Tally tally, JsonNode node, JsonNode block) {
        String tool = block.path("name").asString("");
        JsonNode params = block.path("input");
        String callId = block.path("id").asString("");
        if (EDITS.contains(tool)) {
            String path = params.path("file_path").asString(params.path("notebook_path").asString(""));
            if (!path.isEmpty()) {
                tally.files.add(relativize(path, node.path("cwd").asString("")));
            }
        } else if (SUBAGENT_TOOLS.contains(tool)) {
            tally.subagents++;
        } else if ("Bash".equals(tool)) {
            tallyBash(tally, params.path("command").asString(""), callId);
        }
    }

    private static void tallyBash(Tally tally, String command, String callId) {
        if (command.contains("git commit")) {
            tally.commitCalls.add(callId);
        }
        if (ORACLE.matcher(command).find()) {
            ObjectNode oracle = MAPPER.createObjectNode();
            oracle.put("cmd", command.length() > 160 ? command.substring(0, 160) : command);
            oracle.put("ok", false);
            oracle.put("finished", false);
            tally.oracleByCall.put(callId, oracle);
            tally.oracles.add(oracle);
        }
    }

    /** Applies each {@code tool_result} block of a user turn; true when the turn held at least one. */
    private static boolean tallyToolResults(Tally tally, JsonNode content) {
        boolean toolResult = false;
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("tool_result".equals(block.path("type").asString(""))) {
                    toolResult = true;
                    tallyToolResult(tally, block);
                }
            }
        }
        return toolResult;
    }

    private static void tallyToolResult(Tally tally, JsonNode block) {
        String callId = block.path("tool_use_id").asString("");
        boolean error = block.path("is_error").asBoolean(false);
        ObjectNode oracle = tally.oracleByCall.get(callId);
        if (oracle != null) {
            oracle.put("ok", !error);
            oracle.put("finished", true);
        }
        if (tally.commitCalls.contains(callId) && !error) {
            tally.commits++;
        }
        if (denied(block)) {
            tally.denials++;
        }
    }

    /** True for a {@code tool_result} block that is the user (or the permission prompt) refusing the call. */
    public static boolean denied(JsonNode toolResult) {
        return toolResult.path("is_error").asBoolean(false) && toolResult.path("content").toString().contains("doesn't want to proceed");
    }

    private static void tallyHumanTurn(Tally tally, JsonNode content) {
        tally.humanTurns++;
        if (content.toString().contains("[Request interrupted by user")) {
            tally.interrupts++;
        }
    }

    private static ObjectNode entryOf(String session, Tally tally) {
        Instant first = tally.first;
        Instant last = tally.last;
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("date", first == null ? "" : first.atOffset(ZoneOffset.UTC).toLocalDate().toString());
        entry.put("session", session);
        entry.put("branch", tally.branch);
        entry.put("tokensIn", tally.input);
        entry.put("tokensOut", tally.output);
        entry.put("cacheRead", tally.cacheRead);
        entry.put("cacheCreate", tally.cacheCreate);
        entry.put("wallClockSec", first == null || last == null ? 0 : Duration.between(first, last).toSeconds());
        entry.put("commits", tally.commits);
        ArrayNode touched = entry.putArray("files");
        tally.files.stream().limit(MAX_FILES).forEach(touched::add);
        entry.put("filesTotal", tally.files.size());
        entry.set("oracles", tally.oracles);
        entry.put("nudges", Math.max(tally.humanTurns - 1, 0));
        entry.put("nudgesNote", "approximate: human-typed turns after the first, excluding injected notifications, reminders and command wrappers");
        entry.put("interrupts", tally.interrupts);
        entry.put("denials", tally.denials);
        entry.put("subagents", tally.subagents);
        return entry;
    }

    /** {@code path} relative to the session's working directory when it lies under it, else unchanged. */
    public static String relativize(String path, String cwd) {
        String base = cwd.endsWith("/") ? cwd : cwd + "/";
        return !cwd.isEmpty() && path.startsWith(base) ? path.substring(base.length()) : path;
    }

    /**
     * True for a user turn the harness injected rather than the human typed: a task notification, system reminder,
     * system notification, subagent hand-back frame or slash-command wrapper. Judged on the first text of the turn.
     */
    public static boolean injected(JsonNode content) {
        String text = content.isString() ? content.asString("") : firstText(content);
        String start = text.stripLeading();
        for (String prefix : INJECTED_PREFIXES) {
            if (start.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String firstText(JsonNode content) {
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asString(""))) {
                    return block.path("text").asString("");
                }
            }
        }
        return "";
    }

    /** The line's {@code timestamp}, or null when absent or unparsable. */
    public static @Nullable Instant timestamp(JsonNode node) {
        String text = node.path("timestamp").asString("");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
