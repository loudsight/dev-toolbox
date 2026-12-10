package com.loudsight.syn.core.session;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What filled one worker's context: the context of its first model call, the tools it called, the size of the tool
 * results it was sent (characters of text, roughly four to a token; images are not counted) by tool and the largest few
 * with the call that produced each, and the recorded size of each kind of attachment (an upper bound: not every recorded
 * field reaches the model). A result's own text is never kept; a call is named by its command, path, query or skill,
 * redacted and cut to {@value #TARGET_CHARS} characters.
 */
public final class DigestContextSources {

    public static final int LARGEST = 10;
    public static final int TARGET_CHARS = 160;
    private static final String START_CONTEXT = "startContext";
    private static final String TOOL_CALLS = "toolCalls";
    private static final String RESULT_CHARS = "resultChars";
    private static final String ATTACHMENT_CHARS = "attachmentChars";
    private static final String LARGEST_RESULTS = "largestResults";
    private static final String CHARS = "chars";
    private static final String TOOL = "tool";
    private static final String TARGET = "target";
    private static final String TOOL_USE_ID = "toolUseId";
    /** The summary line shows this many attachment kinds. */
    private static final int KINDS_SHOWN = 4;
    private static final Pattern WORKTREE_PREFIX = Pattern.compile("/[^\\s\"']*?/wt/[^\\s/\"']+/[^\\s/\"']+/");
    private static final List<String> TARGET_FIELDS = List.of("command", "file_path", "skill", "query", "url");
    private static final Call UNKNOWN = new Call("unknown", "");

    private final Map<String, Call> calls = new HashMap<>();
    private final Map<String, Long> toolCalls = new TreeMap<>();
    private final Map<String, Long> resultChars = new TreeMap<>();
    private final Map<String, Long> attachmentChars = new TreeMap<>();
    private final List<Sized> results = new ArrayList<>();
    private long startContext;

    private record Call(String tool, String target) {
    }

    private record Sized(long chars, String id, Call call) {
    }

    /** The context of one model call; only the first non-zero one is kept. */
    public void context(long tokens) {
        if (startContext == 0) {
            startContext = tokens;
        }
    }

    public void call(JsonNode toolUse) {
        String tool = toolUse.path("name").asString("");
        Call call = new Call(tool, target(toolUse.path("input")));
        if (calls.put(toolUse.path("id").asString(""), call) == null) {
            toolCalls.merge(tool, 1L, Long::sum);
        }
    }

    public void result(JsonNode toolResult) {
        String id = toolResult.path("tool_use_id").asString("");
        Call call = calls.getOrDefault(id, UNKNOWN);
        long chars = TranscriptFiles.textChars(toolResult.path("content"));
        resultChars.merge(call.tool(), chars, Long::sum);
        results.add(new Sized(chars, id, call));
    }

    public void attachment(JsonNode attachment) {
        String type = attachment.path("type").asString("");
        if (!type.isEmpty()) {
            attachmentChars.merge(type, (long) attachment.toString().length(), Long::sum);
        }
    }

    /** Adds this worker's context fields to its digest. */
    public void into(ObjectNode entry) {
        entry.put(START_CONTEXT, startContext);
        putCounts(entry.putObject(TOOL_CALLS), toolCalls);
        putCounts(entry.putObject(RESULT_CHARS), resultChars);
        putCounts(entry.putObject(ATTACHMENT_CHARS), attachmentChars);
        ArrayNode largest = entry.putArray(LARGEST_RESULTS);
        results.stream().sorted(Comparator.comparingLong(Sized::chars).reversed()).limit(LARGEST).forEach(sized -> {
            ObjectNode node = largest.addObject();
            node.put(CHARS, sized.chars());
            node.put(TOOL, sized.call().tool());
            node.put(TOOL_USE_ID, sized.id());
            node.put(TARGET, sized.call().target());
        });
    }

    /** A summary line for a digest, then its largest results, at most {@code rows} of them. */
    public static List<String> lines(JsonNode digest, int rows) {
        List<String> lines = new ArrayList<>();
        lines.add(String.format(Locale.ROOT, "%s %s [%s]: start %s, weighted %s; result chars %s; attachment chars %s; tools %s",
                digest.path("agent").asString(""), digest.path("description").asString(""), digest.path("agentType").asString(""),
                SessionUsage.tokens(digest.path(START_CONTEXT).asLong()),
                SessionUsage.tokens(digest.path("weighted").asLong()),
                ranked(digest.path(RESULT_CHARS), Integer.MAX_VALUE), ranked(digest.path(ATTACHMENT_CHARS), KINDS_SHOWN),
                ranked(digest.path(TOOL_CALLS), Integer.MAX_VALUE)));
        JsonNode largest = digest.path(LARGEST_RESULTS);
        for (int i = 0; i < Math.min(rows, largest.size()); i++) {
            JsonNode result = largest.path(i);
            lines.add(String.format(Locale.ROOT, "  %6d %s %s %s", result.path(CHARS).asLong(), result.path(TOOL).asString(""),
                    result.path(TOOL_USE_ID).asString(""), result.path(TARGET).asString("")));
        }
        return lines;
    }

    /**
     * One line naming every tool any of the {@code digests} called, with how many workers called it and how often: the
     * evidence for what an agent type's tools allowlist has to hold.
     */
    public static String toolUse(List<ObjectNode> digests) {
        Map<String, long[]> tools = new TreeMap<>();
        for (ObjectNode digest : digests) {
            for (Map.Entry<String, JsonNode> tool : digest.path(TOOL_CALLS).properties()) {
                long[] totals = tools.computeIfAbsent(tool.getKey(), ignored -> new long[2]);
                totals[0]++;
                totals[1] += tool.getValue().asLong();
            }
        }
        return "tools across " + digests.size() + " workers (workers/calls): " + tools.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, long[]> entry) -> entry.getValue()[0]).reversed())
                .map(entry -> entry.getKey() + " " + entry.getValue()[0] + "/" + entry.getValue()[1])
                .collect(Collectors.joining(", "));
    }

    private static String ranked(JsonNode counts, int limit) {
        return counts.properties().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, JsonNode> entry) -> entry.getValue().asLong()).reversed())
                .limit(limit)
                .map(entry -> entry.getKey() + " " + entry.getValue().asLong())
                .collect(Collectors.joining(", "));
    }

    private static void putCounts(ObjectNode node, Map<String, Long> counts) {
        counts.forEach(node::put);
    }

    /** The call's command, path, query or skill; a read also says which lines it asked for. */
    private static String target(JsonNode input) {
        String value = TARGET_FIELDS.stream().map(field -> input.path(field).asString("")).filter(text -> !text.isEmpty())
                .findFirst().orElse("");
        String range = "";
        if (input.has("file_path") && (input.has("offset") || input.has("limit"))) {
            range = " [offset " + input.path("offset").asLong(1) + ", limit " + input.path("limit").asLong(0) + "]";
        }
        // redact before cutting, so a secret straddling the cut cannot survive as an unrecognised prefix
        String flat = DigestExcerpt.redact(WORKTREE_PREFIX.matcher(value).replaceAll("")).replaceAll("\\s+", " ").strip();
        return (flat.length() <= TARGET_CHARS ? flat : flat.substring(0, TARGET_CHARS) + "...") + range;
    }
}
