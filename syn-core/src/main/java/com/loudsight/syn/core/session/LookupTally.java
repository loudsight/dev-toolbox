package com.loudsight.syn.core.session;

import com.loudsight.syn.core.session.SearchShape.Op;
import com.loudsight.syn.core.session.SearchShape.Query;
import com.loudsight.syn.core.session.ShellLookups.Kind;
import com.loudsight.syn.core.session.ShellLookups.Step;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/**
 * Counts every lookup in the transcripts of main sessions ({@code <dir>/<session>.jsonl}) and workers
 * ({@code <dir>/<session>/subagents/agent-<id>.jsonl}): calls by category, syn lookups by command, and raw searches by
 * {@link SearchShape}, each with the transcripts and sessions it occurs in, the text its results put in context, and how
 * often it ran before the transcript had tried the syn command that answers it. A tool use id seen twice (a resumed
 * session copies its history) is counted once. Only names of shapes and numbers are kept.
 */
public final class LookupTally {

    /** Who made a call, by where the transcript lies. */
    static final int MAIN = 0;
    static final int WORKER = 1;

    /** What one tool call was; a call holding a syn lookup and a raw search is a syn lookup. */
    enum Category {
        GREP_TOOL("Grep/Glob tool"), READ_TOOL("Read tool"), SHELL("shell search"), SYN("syn lookup"), WEB("web"),
        OWN_OUTPUT("own-output read (not a lookup)"), OTHER("other");

        private final String label;

        Category(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }

        boolean lookup() {
            return this != OWN_OUTPUT && this != OTHER;
        }
    }

    /** Calls and result characters, each by role. */
    static final class Count {
        final long[] calls = new long[2];
        final double[] chars = new double[2];

        long allCalls() {
            return calls[MAIN] + calls[WORKER];
        }

        double allChars() {
            return chars[MAIN] + chars[WORKER];
        }
    }

    /** One shape's running totals. */
    static final class Shaped {
        final Count count = new Count();
        final Set<String> transcripts = new HashSet<>();
        final Set<String> sessions = new HashSet<>();
        /** Calls made before the transcript had run a syn lookup that answers this shape. */
        long untried;
    }

    /** A counted call waiting for its result: how many commands share the result, and the shapes among them. */
    private record Pending(Category category, int commands, List<SearchShape> shapes) {
    }

    /** One transcript while it is read. */
    private static final class Transcript {
        final String name;
        final String session;
        final int role;
        final Set<String> tried = new HashSet<>();
        final Map<String, Pending> pending = new HashMap<>();
        boolean counted;

        Transcript(Path file, String session, int role) {
            this.name = file.toString();
            this.session = session;
            this.role = role;
        }
    }

    final Map<Category, Count> categories = new EnumMap<>(Category.class);
    final Map<SearchShape, Shaped> shapes = new EnumMap<>(SearchShape.class);
    /** Syn lookup invocations by command, in calls[] of each. */
    final Map<String, Count> synLookups = new TreeMap<>();
    final int[] transcripts = new int[2];
    final Set<String> sessions = new HashSet<>();
    int duplicates;

    private final Set<String> seen = new HashSet<>();
    private final String from;
    private final LocalDate fromDate;

    private LookupTally(LocalDate fromDate) {
        this.fromDate = fromDate;
        this.from = fromDate.toString();
    }

    Count category(Category category) {
        return categories.getOrDefault(category, new Count());
    }

    /** The lookups on or after {@code from} (UTC) in the transcripts of {@code directories}, main sessions read first. */
    public static LookupTally read(List<Path> directories, LocalDate from) throws IOException {
        LookupTally tally = new LookupTally(from);
        for (Path directory : directories) {
            for (Path file : SessionWorkflows.transcriptFiles(directory)) {
                if (!TranscriptFiles.modifiedBefore(file, tally.fromDate)) {
                    String name = String.valueOf(file.getFileName());
                    tally.add(new Transcript(file, name.substring(0, name.length() - ".jsonl".length()), MAIN), file);
                }
            }
        }
        for (Path directory : directories) {
            for (Path session : sessionDirectories(directory)) {
                for (Path file : TranscriptFiles.workers(session, tally.fromDate)) {
                    tally.add(new Transcript(file, String.valueOf(session.getFileName()), WORKER), file);
                }
            }
        }
        return tally;
    }

    private static List<Path> sessionDirectories(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> listed = Files.list(directory)) {
            return listed.filter(path -> Files.isDirectory(path.resolve("subagents"))).sorted().toList();
        }
    }

    private void add(Transcript transcript, Path file) {
        // decodes leniently: one broken character must not lose a whole transcript
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.contains("\"tool_")) {
                    continue;
                }
                JsonNode node = SessionLedger.parse(line);
                if (node != null) {
                    record(transcript, node);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (transcript.counted) {
            transcripts[transcript.role]++;
            sessions.add(transcript.session);
        }
    }

    private void record(Transcript transcript, JsonNode node) {
        String type = node.path("type").asString("");
        boolean inWindow = node.path("timestamp").asString("").compareTo(from) >= 0;
        for (JsonNode block : node.path("message").path("content")) {
            String kind = block.path("type").asString("");
            if ("assistant".equals(type) && "tool_use".equals(kind)) {
                call(transcript, block, node.path("cwd").asString(""), inWindow);
            } else if ("user".equals(type) && "tool_result".equals(kind)) {
                result(transcript, block);
            }
        }
    }

    /** Counts a call once; one out of the window or already counted still shows which syn lookups were tried. */
    private void call(Transcript transcript, JsonNode block, String directory, boolean inWindow) {
        List<Step> steps = new ArrayList<>();
        Category category = categorise(block.path("name").asString(""), block.path("input"), directory, steps);
        String id = block.path("id").asString("");
        boolean repeated = inWindow && !seen.add(id);
        if (repeated) {
            duplicates++;
        }
        boolean counted = inWindow && !repeated;
        Set<SearchShape> found = EnumSet.noneOf(SearchShape.class);
        Set<SearchShape> untried = EnumSet.noneOf(SearchShape.class);
        List<SearchShape> shares = new ArrayList<>();
        // in order, so a syn lookup earlier in the same call counts as tried
        for (Step step : steps) {
            SearchShape shape = step.shape();
            if (shape != null) {
                shares.add(shape);
                found.add(shape);
                if (untried(transcript, shape)) {
                    untried.add(shape);
                }
            } else if (step.kind() == Kind.SYN) {
                syn(transcript, step.syn(), counted);
            }
        }
        if (counted) {
            transcript.counted = true;
            categories.computeIfAbsent(category, ignored -> new Count()).calls[transcript.role]++;
            found.forEach(shape -> count(transcript, shape, untried.contains(shape)));
            transcript.pending.put(id, new Pending(category, Math.max(steps.size(), 1), shares));
        }
    }

    /** Whether a syn lookup answers {@code shape} and the transcript has run none of them. */
    private static boolean untried(Transcript transcript, SearchShape shape) {
        Set<String> answers = shape.answeredBy();
        return !answers.isEmpty() && Collections.disjoint(transcript.tried, answers);
    }

    private void syn(Transcript transcript, String command, boolean counted) {
        transcript.tried.add(command);
        if (counted) {
            synLookups.computeIfAbsent(command, ignored -> new Count()).calls[transcript.role]++;
        }
    }

    private void count(Transcript transcript, SearchShape shape, boolean untried) {
        Shaped shaped = shapes.computeIfAbsent(shape, ignored -> new Shaped());
        shaped.count.calls[transcript.role]++;
        shaped.transcripts.add(transcript.name);
        shaped.sessions.add(transcript.session);
        if (untried) {
            shaped.untried++;
        }
    }

    /** The call's category; {@code steps} receives its commands, one for a tool that is not Bash. */
    private static Category categorise(String tool, JsonNode input, String directory, List<Step> steps) {
        return switch (tool) {
            case "Bash" -> {
                steps.addAll(ShellLookups.of(input.path("command").asString(""), directory));
                yield shellCategory(steps);
            }
            case "Grep", "Glob" -> {
                Step step = ShellLookups.classify(searchQuery("Glob".equals(tool), input, directory));
                steps.add(step);
                yield step.kind() == Kind.OWN_OUTPUT ? Category.OWN_OUTPUT : Category.GREP_TOOL;
            }
            case "Read" -> SearchShape.ownOutput(input.path("file_path").asString("")) ? Category.OWN_OUTPUT : Category.READ_TOOL;
            case "WebSearch", "WebFetch" -> Category.WEB;
            default -> Category.OTHER;
        };
    }

    private static Category shellCategory(List<Step> steps) {
        if (has(steps, Kind.SYN)) {
            return Category.SYN;
        }
        if (has(steps, Kind.SEARCH)) {
            return Category.SHELL;
        }
        return has(steps, Kind.OWN_OUTPUT) ? Category.OWN_OUTPUT : Category.OTHER;
    }

    /** What a Grep or Glob tool call asked for, in the terms of a shell search. */
    private static Query searchQuery(boolean glob, JsonNode input, String directory) {
        String filter = input.path(glob ? "pattern" : "glob").asString("");
        String type = input.path("type").asString("");
        List<String> globs = Stream.of(filter, type.isEmpty() ? "" : "*." + type).filter(text -> !text.isEmpty()).toList();
        return new Query(glob ? Op.LOCATE : Op.GREP, glob ? "" : input.path("pattern").asString(""),
                List.of(input.path("path").asString(directory)), globs);
    }

    private static boolean has(List<Step> steps, Kind kind) {
        return steps.stream().anyMatch(step -> step.kind() == kind);
    }

    /** Adds a result's text to its call's category, and an even share of it to each searching command of the call. */
    private void result(Transcript transcript, JsonNode block) {
        Pending call = transcript.pending.remove(block.path("tool_use_id").asString(""));
        if (call == null) {
            return;
        }
        long chars = TranscriptFiles.textChars(block.path("content"));
        categories.computeIfAbsent(call.category(), ignored -> new Count()).chars[transcript.role] += chars;
        for (SearchShape shape : call.shapes()) {
            Shaped shaped = shapes.get(shape);
            if (shaped != null) {
                shaped.count.chars[transcript.role] += (double) chars / call.commands();
            }
        }
    }
}
